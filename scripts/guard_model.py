"""Single local GGUF worker. Reads only the public request on stdin. No filesystem tools."""
import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

import llama_cpp

SCHEMA = {
    "type": "object",
    "properties": {"expression": {"type": "string"}},
    "required": ["expression"],
    "additionalProperties": False,
}
SETTINGS = dict(max_tokens=144, temperature=0.6, top_p=0.95, top_k=40, repeat_penalty=1.05)


def expression_grammar(params):
    # Only the public signature is available. Precedence and types remain javac's decision.
    names = " | ".join(json.dumps(name) for name in params)
    rules = r'''
root ::= "{" ws "\"expression\"" ws ":" ws "\"" ws expr ws "\"" ws "}"
ws ::= " "?
expr ::= operand (ws op ws operand)*
operand ::= (unary ws)? atom
unary ::= "!" | "-" | "+" | "~"
atom ::= "(" ws expr ws ")" | var | "true" | "false" | number
op ::= "&&" | "||" | "==" | "!=" | "<" | ">" | "<=" | ">=" | "+" | "-" | "*" | "/" | "%" | "&" | "|" | "^" | "<<" | ">>" | ">>>"
number ::= ("0" | [1-9] [0-9]* | "0" [xX] [0-9a-fA-F]+) [lL]?
var ::= '''
    return llama_cpp.LlamaGrammar.from_string(rules + names + "\n", verbose=False)


def emit(record):
    print(json.dumps(record, ensure_ascii=True, separators=(",", ":")), flush=True)


def prompt(request):
    params = ", ".join("int " + name for name in request["params"])
    lines = [
        "Repair ONE Java 17 boolean predicate. Meet the full contract for all valid inputs.",
        "Contract: " + request["contract"],
        "Buggy code: boolean check(" + params + ") { return " + request["buggy"] + "; }",
        "Use only the listed parameters, numeric literals (including 1L), booleans, parentheses,",
        "arithmetic, comparison, logical or bitwise operators. No calls, fields, casts or ternary.",
        "Consider Java integer overflow and exact boundaries.",
    ]
    for item in request["history"]:
        lines.extend(["Previous expression: " + item["expression"], "Test feedback: " + item["feedback"]])
    lines.append('Call propose_guard. Output only {"expression":"<corrected boolean expression>"} without return or semicolon.')
    return "<｜User｜>" + "\n".join(lines) + "<｜Assistant｜><think>\n\n</think>\n\n"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--model", required=True, type=Path)
    p.add_argument("--gpu-layers", type=int, default=-1)
    p.add_argument("--decoding", choices=("json", "grammar"), default="grammar")
    args = p.parse_args()
    with args.model.open("rb") as fp:
        sha = hashlib.file_digest(fp, "sha256").hexdigest()
    llm = llama_cpp.Llama(model_path=str(args.model), n_ctx=4096, n_threads=4,
                          n_gpu_layers=args.gpu_layers, verbose=False)
    emit({"ready": True, "model": llm.metadata.get("general.name", "unknown"), "decoding": args.decoding,
          "sha256": sha, "llamaCppPython": llama_cpp.__version__, "settings": SETTINGS,
          "gpuLayersRequested": args.gpu_layers, "context": 4096,
          "workerSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest()})
    for line in sys.stdin:
        try:
            request = json.loads(line)
            grammar = expression_grammar(request["params"]) if args.decoding == "grammar" else \
                llama_cpp.LlamaGrammar.from_json_schema(json.dumps(SCHEMA), verbose=False)
            llm.reset()
            start = time.monotonic()
            answer = llm.create_completion(prompt(request), grammar=grammar, seed=request["seed"], **SETTINGS)
            elapsed = int((time.monotonic() - start) * 1000)
            choice = answer["choices"][0]
            try:
                expression = json.loads(choice["text"])["expression"] if choice["finish_reason"] == "stop" else ""
                if not isinstance(expression, str) or len(expression) > 512:
                    expression = ""
            except (ValueError, KeyError, TypeError):
                expression = ""
            emit({"expression": expression, "promptTokens": answer["usage"]["prompt_tokens"],
                  "generatedTokens": answer["usage"]["completion_tokens"], "durationMs": elapsed})
        except Exception as error:
            emit({"error": type(error).__name__})


if __name__ == "__main__":
    main()
