package dev.youagent.repair;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;

import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * Compile only primitives rebuilt from a small AST. Never put raw model text into javac.
 * No method calls, member access, allocation, assignment, strings, comments or loops.
 */
final class GuardCompiler {
    private static final Set<String> BINARY = Set.of("||", "&&", "==", "!=", "<", ">", "<=", ">=",
            "+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>", ">>>");
    private static final Set<UnaryExpr.Operator> UNARY = Set.of(UnaryExpr.Operator.LOGICAL_COMPLEMENT,
            UnaryExpr.Operator.MINUS, UnaryExpr.Operator.PLUS, UnaryExpr.Operator.BITWISE_COMPLEMENT);
    private static final String CLASS_NAME = "CandidateGuard";

    private GuardCompiler() {}

    static String normalize(String input, List<String> params) {
        if (input == null || input.isBlank() || input.length() > 320
                || !input.matches("[a-zA-Z0-9_ ()+*/%&|!~^=<>\\t\\-]+")
                || input.contains("//") || input.contains("/*")) {
            throw new IllegalArgumentException("Use a single Java expression with int parameters, no comments or statements.");
        }
        var result = new JavaParser().parseExpression(input);
        if (!result.isSuccessful()) throw new IllegalArgumentException("Invalid Java expression.");
        Expression root = result.getResult().orElseThrow();
        if (root.stream().limit(100).count() >= 100) throw new IllegalArgumentException("Too many AST nodes.");
        return rebuild(root, params, 0);
    }

    private static String rebuild(Expression expr, List<String> params, int depth) {
        if (depth > 24) throw new IllegalArgumentException("Expression nesting exceeds 24.");
        if (expr.isEnclosedExpr()) return rebuild(expr.asEnclosedExpr().getInner(), params, depth + 1);
        if (expr.isNameExpr()) {
            String name = expr.asNameExpr().getNameAsString();
            if (params.contains(name)) return name;
        }
        if (expr.isBooleanLiteralExpr()) return Boolean.toString(expr.asBooleanLiteralExpr().getValue());
        if (expr.isIntegerLiteralExpr() || expr.isLongLiteralExpr()) {
            String value = expr.asLiteralStringValueExpr().getValue();
            if (value.matches("(0|[1-9][0-9]{0,18}|0[xX][0-9a-fA-F]{1,16})[lL]?")) return value;
        }
        if (expr.isUnaryExpr()) {
            var unary = expr.asUnaryExpr();
            if (UNARY.contains(unary.getOperator()))
                return "(" + unary.getOperator().asString() + " " + rebuild(unary.getExpression(), params, depth + 1) + ")";
        }
        if (expr.isBinaryExpr()) {
            var binary = expr.asBinaryExpr();
            String op = binary.getOperator().asString();
            if (BINARY.contains(op)) return "(" + rebuild(binary.getLeft(), params, depth + 1)
                    + " " + op + " " + rebuild(binary.getRight(), params, depth + 1) + ")";
        }
        throw new IllegalArgumentException("Use only declared int parameters, numbers, booleans and pure operators.");
    }

    static Predicate<int[]> compile(List<String> params, String input) {
        String expression = normalize(input, params);
        String declarations = IntStream.range(0, params.size())
                .mapToObj(i -> "int " + params.get(i) + "=inputValues[" + i + "];")
                .collect(java.util.stream.Collectors.joining());
        String source = "public final class " + CLASS_NAME + " implements java.util.function.Predicate<int[]> {"
                + " public boolean test(int[] inputValues) { " + declarations + " return " + expression + "; } }";
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A full JDK 17+ is required.");
        var file = new SimpleJavaFileObject(URI.create("string:///" + CLASS_NAME + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignoreErrors) { return source; }
        };
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var standard = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
        var bytes = new ByteArrayOutputStream();
        try (var manager = new ForwardingJavaFileManager<>(standard) {
            @Override public JavaFileObject getJavaFileForOutput(Location location, String name,
                    JavaFileObject.Kind kind, FileObject sibling) throws IOException {
                if (!CLASS_NAME.equals(name) || kind != JavaFileObject.Kind.CLASS)
                    throw new IOException("unexpected compiler output");
                return new SimpleJavaFileObject(URI.create("memory:///" + CLASS_NAME + ".class"), kind) {
                    @Override public OutputStream openOutputStream() { return bytes; }
                };
            }
        }) {
            Boolean ok = compiler.getTask(null, manager, diagnostics,
                    List.of("--release", "17", "-proc:none", "-g:none", "-implicit:none", "-classpath", ""),
                    null, List.of(file)).call();
            if (!Boolean.TRUE.equals(ok)) {
                throw new IllegalArgumentException("javac rejected the expression. Return boolean and use Java int operators.");
            }
            return new Bytecode().instantiate(bytes.toByteArray());
        } catch (IOException | ReflectiveOperationException failure) {
            throw new IllegalStateException("Unable to run the guard compiler.", failure);
        }
    }

    private static final class Bytecode extends ClassLoader {
        Bytecode() { super(ClassLoader.getPlatformClassLoader()); }

        @SuppressWarnings("unchecked")
        Predicate<int[]> instantiate(byte[] bytes) throws ReflectiveOperationException {
            return (Predicate<int[]>) defineClass(CLASS_NAME, bytes, 0, bytes.length).getConstructor().newInstance();
        }
    }
}
