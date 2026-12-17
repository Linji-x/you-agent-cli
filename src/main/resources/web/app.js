'use strict';
const $ = id => document.getElementById(id);
const modes = {
  DEMO: ['脚本演示 · 反例纠错', '脚本先提交错误补丁，再根据失败用例修改。每一轮都实际编译 Java。'],
  OVERFIT: ['脚本演示 · 公开测试漏判', '候选补丁能通过公开示例。观察额外验收如何找到它漏掉的边界。'],
  CLAIM: ['脚本演示 · 空口报完成', '模拟模型直接结束。没有提交补丁时，任务会被拒绝。'],
  REPLAY: ['DeepSeek 7B · 记录重验', '使用本地 7B 模型的历史输出，重新编译并验收。不会重新请求模型。'],
  LOCAL: ['DeepSeek · 本地推理', '在当前机器生成表达式，失败时最多再试两次。']
};
const states = {
  QUEUED:'等待执行', RUNNING:'执行中', ACCEPTED:'验收通过', REJECTED:'验收未通过',
  FAILED:'执行出错', CANCELLED:'已取消', INTERRUPTED:'已中断'
};
const descriptions = {
  QUEUED:'任务入队', RUNNING:'开始执行', MODEL_REQUEST:'请求候选补丁', MODEL_RESPONSE:'收到模型响应',
  TOOL_CALL:'调用 propose_guard', TOOL_RESULT:'公开用例返回', TERMINATED:'结束执行循环', ...states
};
let catalog, run, source, current, latestKey, latestBody, pending;
let epoch = 0;
function tag(name, value, cls) {
  const element = document.createElement(name);
  if (value !== undefined) element.textContent = String(value);
  if (cls) element.className = cls;
  return element;
}
function text(id, value) { $(id).textContent = value; }
function warn(message) { text('notice',message || ''); $('notice').hidden = !message; }
function flag(state) {
  if (state === 'ACCEPTED') return 'pass';
  return ['CANCELLED','INTERRUPTED','FAILED','REJECTED'].includes(state) ? 'fail' : '';
}
const busy = state => state === 'RUNNING' || state === 'QUEUED';
const taskFor = id => catalog.tasks.find(t => t.id === id);
async function api(url, options) {
  const response = await fetch(url,options);
  const data = await response.json();
  if (!response.ok) throw new Error(response.status + ' · ' + data.error);
  return data;
}
function field(label, value, style) {
  const box = tag('div',undefined,'metric');
  box.append(tag('span',label,'tiny'),tag('strong',value,style));
  $('metrics').append(box);
}
function score(check) { return check && check.compiled ? check.passed + ' / ' + check.total : '—'; }
function color(check) { return !check ? '' : check.compiled && check.passed === check.total ? 'pass' : 'fail'; }
function line(n, change, code) {
  const row = tag('div',undefined,'line ' + (change === '+' ? 'plus' : change === '−' ? 'remove' : ''));
  row.append(tag('span',n),tag('span',change),tag('div',code));
  $('code').append(row);
}
function step(n, title, code, detail, cls) {
  const row = tag('div',undefined,'step');
  const body = tag('div');
  body.append(tag('b',title,cls));
  if (code) body.append(tag('code',code));
  if (detail) body.append(tag('p',detail));
  row.append(tag('span',n,'number'),body);
  $('steps').append(row);
}
function addEvent(event) {
  if (event.seq <= current) return;
  current = event.seq;
  const row = tag('div',undefined,'event');
  const body = tag('div');
  body.append(tag('b',descriptions[event.type] || event.type));
  if (event.invocation) body.append(tag('span','  ·  ' + event.invocation,'tiny'));
  if (event.message) body.append(tag('code',event.message));
  row.append(tag('span','#' + event.seq,'tiny'),body);
  $('events').append(row);
  text('traceNote','已记录 ' + current + ' 条事件');
}
function render(item, spec) {
  run = item;
  spec = item ? item.spec : spec;
  const task = taskFor(spec.task);
  const result = item && item.result;
  const attempts = result?.attempts || [];
  const last = attempts.at(-1);
  const state = item?.state;
  const recorded = spec.mode === 'REPLAY';
  const scripted = !recorded && spec.mode !== 'LOCAL';
  text('origin',task.origin === 'custom' ? 'JAVA 17 · 业务规则' : 'DEFECTS4J 改编 · ' + task.origin);
  text('source',modes[spec.mode][0] + (scripted ? '' : '  /  种子 ' + spec.seed));
  text('title',task.title);
  text('status',states[state] || '待运行');
  $('status').className = 'badge ' + flag(state);
  text('info',item ? '任务 ' + item.id.slice(0,8) + '   ·   ' + new Date(item.createdAt).toLocaleTimeString('zh-CN',{hour12:false}) +
       (result ? '   ·   ' + (recorded ? '重验耗时 ' : '耗时 ') + result.elapsedMs + ' ms' : '') :
       '公开用例 ' + task.visible.length + ' 个   ·   额外验收 ' + task.extraChecks + ' 个');
  $('cancel').hidden = !busy(state);
  $('code').replaceChildren();
  line(1,'','boolean check(' + task.params.map(p => 'int ' + p).join(', ') + ') {');
  line(2,last ? '−' : '','    return ' + task.buggy + ';');
  if (last) line(2,'+','    return ' + last.proposal.expression + ';');
  line(3,'','}');
  text('change',last ? '候选补丁 · 1 行' : '原始代码');
  text('description',task.contract);
  $('tests').replaceChildren(...task.visible.map(v => tag('div','check(' + v.values.join(', ') + ') → ' + v.expected)));
  $('metrics').replaceChildren();
  field('原始公开测试',score(result?.initial),color(result?.initial));
  field('补丁公开测试',score(last?.visible),color(last?.visible));
  field('固定验收 · 含公开',score(result?.last),color(result?.last));
  field(scripted ? '脚本响应' : recorded ? '原始模型调用' : '模型调用',result ? result.generations.length + ' 次' : '—');
  $('steps').replaceChildren();
  if (!item) {
    step('1','提交候选补丁','',modes[spec.mode][1]);
    step('2','根据公开测试修正','', 'Java 编译器检查类型。公开测试失败时返回第一个反例。');
    step('3','独立验收','', '执行循环结束后，再次编译候选补丁并运行完整用例。');
  } else if (!result) {
    step('·',states[state],'',busy(state) ? '可切换到事件流查看实时进度。' : '未保存已验收的补丁。');
  } else {
    for (const [i, attempt] of attempts.entries()) {
      const check = attempt.visible;
      const ok = color(check) === 'pass';
      step(i+1,'第 ' + (i+1) + ' 轮  ·  ' + (ok ? '公开用例通过' : check.compiled ? '发现反例' : '编译前检查或类型检查失败'),
           attempt.proposal.expression,ok ? score(check) + ' 条公开测试通过，停止生成。' : check.detail,ok ? 'passText':'failText');
    }
    if (!last) step('×','没有可验收的补丁','',state === 'FAILED' ? '模型服务调用失败。' : '执行循环结束，未提交候选表达式。','failText');
    if (result.last) {
      const ok = color(result.last) === 'pass';
      step(ok ? '✓' : '×',ok ? '固定验收通过' : '固定验收未通过','',
        ok ? '重新编译后通过 ' + result.last.total + ' 条用例，含 ' + task.extraChecks + ' 条额外检查。' :
        result.last.detail, ok ? 'passText' : 'failText');
    }
    if (result.audit) {
      const {checked,failures,firstMismatch} = result.audit;
      step(failures ? '×' : '✓',failures ? '边界检查拦截了错误补丁' : '边界检查通过',firstMismatch,
        '与独立参考实现对比 ' + checked.toLocaleString('zh-CN') + ' 组输入，发现 ' + failures + ' 组不一致。',
        failures ? 'failText' : 'passText');
    }
  }
  text('foot',recorded ? '模型记录来自 DeepSeek R1 Distill Qwen 7B，采用语法约束与反例反馈。仅重验历史补丁，不重新推理。'
       : scripted ? '脚本仅模拟模型响应。编译、测试、队列和事件记录均在本机执行。' : '本地 GGUF 推理。仅支持受限的 Java 布尔表达式，模型看不到额外验收用例。');
}
function spec() { return {task:$('task').value,mode:$('mode').value,seed:Number($('seed').value)}; }
function syncControls() {
  const mode = $('mode').value;
  const limited = mode === 'DEMO' || mode === 'OVERFIT';
  $('task').disabled = limited;
  if (limited) $('task').value = 'short-year';
  $('seeds').hidden = !['REPLAY','LOCAL'].includes(mode);
  text('guide',modes[mode][1]);
}
function reset() {
  ++epoch;
  if (source) source.close();
  current = 0;
  $('events').replaceChildren();
  text('traceNote','');
  warn();
}
async function list() {
  const rows = await api('/api/runs');
  $('recent').replaceChildren();
  if (!rows.length) $('recent').append(tag('p','尚无记录，运行后可在这里重看。','empty'));
  for (const item of rows) {
    const b = tag('button',undefined,'recent' + (item.id === run?.id ? ' selected' : ''));
    const title = tag('div');
    title.append(tag('b',taskFor(item.spec.task).title),tag('small',states[item.state] + ' · ' + item.id.slice(0,6)));
    b.append(tag('span','','dot ' + flag(item.state)),title,
      tag('span',new Date(item.createdAt).toLocaleTimeString('zh-CN',{hour:'2-digit',minute:'2-digit',hour12:false}),'tiny'));
    b.onclick = () => openRun(item).catch(e => warn(e.message));
    $('recent').append(b);
  }
  return rows;
}
async function openRun(item) {
  reset();
  const token = epoch;
  const url = '/api/runs/' + item.id;
  render(item);
  const live = new EventSource(url + '/stream');
  source = live;
  live.onmessage = async msg => {
    if (token !== epoch) return;
    const event = JSON.parse(msg.data);
    addEvent(event);
    if (event.type === 'RUNNING' && busy(run?.state)) {
      text('status','执行中');
      $('cancel').hidden = false;
    }
    if (states[event.type] && !busy(event.type)) {
      live.close();
      const final = await api(url);
      if (token !== epoch) return;
      render(final);
      await list();
    }
  };
  live.onerror = () => {
    if (token === epoch && live.readyState !== EventSource.CLOSED) text('traceNote','正在重连事件流…');
  };
  await list();
}
function preview() {
  syncControls();
  reset();
  render(null,spec());
  $('retry').hidden = true;
  for (const el of document.querySelectorAll('.selected')) el.classList.remove('selected');
}
async function submit(again) {
  if (pending) return;
  pending = true;
  $('start').disabled = $('retry').disabled = true;
  try {
    if (!again) {
      latestBody = JSON.stringify(spec());
      latestKey = crypto.randomUUID();
    }
    $('retry').hidden = false;
    const item = await api('/api/runs',{method:'POST',headers:{'Content-Type':'application/json',
      'Idempotency-Key':latestKey},body:latestBody});
    await openRun(item);
  } catch (e) { warn(e.message); }
  finally {
    pending = false;
    $('start').disabled = $('retry').disabled = false;
  }
}
async function init() {
  catalog = await api('/api/catalog');
  text('connection','本机已连接');
  $('connection').classList.add('online');
  if (catalog.replay) $('mode').prepend(new Option(modes.REPLAY[0],'REPLAY'));
  if (catalog.local) $('mode').append(new Option(modes.LOCAL[0],'LOCAL'));
  for (const t of catalog.tasks) $('task').append(new Option(t.title,t.id));
  for (const seed of catalog.seeds) $('seed').append(new Option(String(seed),String(seed)));
  $('mode').value = catalog.replay ? 'REPLAY' : 'DEMO';
  if (catalog.replay) $('task').value = 'page-range';
  for (const id of ['mode','task','seed']) $(id).onchange = preview;
  $('start').disabled = false;
  $('start').onclick = () => submit(false);
  $('retry').onclick = () => submit(true);
  $('refresh').onclick = () => list().catch(e => warn(e.message));
  $('cancel').onclick = () => {
    if (run) api('/api/runs/' + run.id,{method:'DELETE'}).catch(e => warn(e.message));
  };
  for (const tab of ['attemptTab','eventTab']) $(tab).onclick = () => {
    $('steps').hidden = tab === 'eventTab';
    $('events').hidden = tab === 'attemptTab';
    $('attemptTab').classList.toggle('active',tab === 'attemptTab');
    $('eventTab').classList.toggle('active',tab === 'eventTab');
  };
  preview();
  const rows = await list();
  if (rows.length && epoch === 1) await openRun(rows[0]);
}
init().catch(e => { text('connection','连接异常'); warn(e.message); });
