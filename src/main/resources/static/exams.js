'use strict';

const $ = selector => document.querySelector(selector);
const panel = $('#detail');
const list = $('#list');
const drafts = new Map();
let inviteToken = new URLSearchParams(location.hash.slice(1)).get('invite');
if (inviteToken) history.replaceState(null, '', location.pathname);
let token = '', teacher = false, identity, selected, busy = false;

function element(tag, text, className) {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    if (className) node.className = className;
    return node;
}
function row(...children) {
    const node = element('div', undefined, 'row');
    node.append(...children);
    return node;
}
function message(text = '', failed = false) {
    $('#status').classList.toggle('error', failed);
    $('#status').textContent = text;
}
function action(callback) {
    return async event => {
        event.preventDefault();
        if (busy) return;
        busy = true;
        message();
        const button = event.submitter || event.currentTarget;
        button.disabled = true;
        try { await callback(); }
        catch (error) { message(error.message, true); }
        finally { button.disabled = false; busy = false; }
    };
}
function button(label, callback, style = 'secondary') {
    const btn = element('button', label, style);
    btn.type = 'button';
    btn.onclick = action(callback);
    return btn;
}
function table(columns, records) {
    const holder = element('div', undefined, 'scroll');
    const root = element('table');
    const header = root.createTHead().insertRow();
    columns.forEach(col => header.append(element('th', col)));
    const body = root.createTBody();
    records.forEach(values => {
        const tr = body.insertRow();
        values.forEach(value => tr.insertCell().append(value ?? '—'));
    });
    holder.append(root);
    return holder;
}
const date = iso => new Date(iso).toLocaleString('ko-KR', {dateStyle:'medium', timeStyle:'short'});
const template = id => $(id).content.cloneNode(true);
const groupPath = 'teaching/groups';
const directory = 'teaching/directory/';
const examPath = () => teacher ? 'teaching/exams' : 'exams';
const current = () => examPath() + '/' + selected;
const authPath = () => 'exams/session?role=' + (teacher ? 'teacher' : 'student');

async function api(path, method = 'GET', body, key, credential = token) {
    const headers = {Authorization: 'Bearer ' + credential};
    if (key) headers['Idempotency-Key'] = key;
    if (body) headers['Content-Type'] = 'application/json';
    const res = await fetch(path, {method, headers, body: body == null ? undefined : JSON.stringify(body), cache: 'no-store',
        credentials:'omit', redirect:'error', signal: AbortSignal.timeout(20000)});
    const data = await res.json().catch(() => null);
    if (res.status === 401) throw Error('위임이 만료됐어요. 토큰 교체 후 다시 시도하세요.');
    if (!res.ok) throw Error(data?.detail || '권한과 시험 상태를 확인하세요. (' + res.status + ')');
    return data;
}

$('#connect').onsubmit = action(async () => {
    teacher = $('#role').value === 'teacher';
    const next = $('#token').value.trim();
    $('#token').value = '';
    identity = await api(authPath(), 'GET', null, null, next);
    token = next;
    $('#app').hidden = $('#logout').hidden = $('#renew').hidden = false;
    $('#groups').hidden = $('#draft').hidden = !teacher;
    $('#login').hidden = true;
    $('#invited').hidden = teacher || !inviteToken;
    $('#heading').textContent = teacher ? '시험 운영' : '내 시험';
    await refresh();
});
$('#accept').onclick = action(async () => {
    await api('exams/invitations/accept', 'POST', {token:inviteToken});
    inviteToken = null;
    $('#invited').hidden = true;
    await refresh();
    message('참여했어요. 교사가 공지한 새 시험부터 응시할 수 있습니다.');
});
$('#renew').onclick = () => $('#renew-dialog').showModal();
$('#cancel').onclick = () => { $('#replacement').value = ''; $('#renew-dialog').close(); };
$('#replace').onsubmit = action(async () => {
    const next = $('#replacement').value.trim();
    $('#replacement').value = '';
    $('#renew-dialog').close();
    const check = await api(authPath(), 'GET', null, null, next);
    if (identity.userId !== check.userId) throw Error('같은 계정의 위임 토큰을 사용하세요.');
    token = next;
    message('토큰을 교체했어요. 작성하던 내용을 계속 사용할 수 있어요.');
});
$('#logout').onclick = () => location.reload();
window.addEventListener('pagehide', () => {
    token = '';
    drafts.clear();
    panel.replaceChildren();
    list.replaceChildren();
});
window.addEventListener('pageshow', event => { if (event.persisted) location.reload(); });
$('#refresh').onclick = action(() => refresh(selected));
$('#groups').onclick = action(openGroups);
$('#draft').onclick = action(openDraft);

async function refresh(id) {
    const exams = await api(examPath());
    list.replaceChildren();
    for (const item of exams) {
        const btn = button(item.title, () => choose(item));
        btn.dataset.id = String(item.id);
        btn.append(element('small', '#' + item.id + ' · ' + phase(item)), element('small', date(item.startsAt)));
        list.append(btn);
    }
    const exam = exams.find(e => e.id === id) || exams[0];
    if (exam) await choose(exam);
    else panel.replaceChildren(element('h2', teacher ? '첫 시험을 준비해 보세요.' : '배정된 시험이 없습니다.'),
        element('p', teacher ? '응시 그룹을 등록한 뒤 시험 만들기를 선택하세요.' : '교사가 공지한 시험이 여기에 표시됩니다.'));
}
function phase(item) {
    if (!item.scheduled) return '공지 전';
    if (item.released) return '결과 공개';
    if (item.closedAt || Date.now() >= Date.parse(item.endsAt)) return '종료';
    return Date.now() < Date.parse(item.startsAt) ? '예정' : '진행 중';
}
async function choose(item) {
    selected = item.id;
    list.querySelectorAll('button').forEach(btn => btn.classList.toggle('active', btn.dataset.id === String(item.id)));
    panel.replaceChildren(element('div', '시험 #' + item.id + '  /  ' + phase(item), 'eyebrow'), element('h2', item.title),
        element('p', date(item.startsAt) + ' ~ ' + date(item.closedAt || item.endsAt)),
        element('p', item.totalPoints + '점  ·  문제당 ' + item.attemptLimit + '회  ·  ' + item.languages.join(', ')),
        element('p', item.notice));
    if (teacher) return manage(item);
    const buttons = row(button('입장하기', enter, 'primary'), button('접수 내역', showReceipts));
    if (item.released) buttons.append(button('내 결과', showResult));
    panel.append(buttons, element('div'));
}
async function showReceipts() {
    const records = await api(current() + '/submissions');
    panel.lastChild.replaceChildren(table(['접수 번호','문제','언어','접수 시각'],
        records.map(r => [r.id, r.problemId, r.language, date(r.submittedAt)])));
}
async function showResult() {
    const result = await api(current() + '/result');
    panel.lastChild.replaceChildren(element('h2', result.score == null ? '미응시' : result.score + ' / ' + result.totalPoints + '점'),
        table(['접수 번호','문제','판정'], result.submissions.map(s => [s.id, s.problemId, s.verdict])));
}
async function enter() {
    const paper = await api(current() + '/enter', 'POST');
    const tabs = row(), content = element('div');
    content.className = 'answer';
    const exam = paper.exam;
    panel.replaceChildren(element('h2', exam.title), element('small', '마감 ' + date(exam.endsAt) + ' · 문제당 최대 ' + exam.attemptLimit + '회'), tabs, content);
    function problem(q) {
        const draft = drafts.get(q.id) || {language:exam.languages[0], sourceCode:'', key:null};
        drafts.set(q.id, draft);
        const language = element('select');
        language.setAttribute('aria-label', '답안 언어');
        for (const lang of exam.languages) language.add(new Option(lang, lang));
        language.value = draft.language;
        language.onchange = () => { draft.language = language.value; draft.key = null; };
        const editor = element('textarea');
        editor.id = 'code';
        editor.setAttribute('aria-label', '소스 코드');
        editor.placeholder = '여기에 코드를 입력하세요.';
        editor.spellcheck = false;
        editor.value = draft.sourceCode;
        editor.oninput = () => { draft.sourceCode = editor.value; draft.key = null; };
        const save = button('답안 제출', async () => {
            if (!draft.sourceCode.trim()) throw Error('답안을 입력하세요.');
            draft.key ||= crypto.randomUUID();
            const result = await api(current() + '/submissions', 'POST',
                {problemId:q.id, language:draft.language, sourceCode:draft.sourceCode}, draft.key);
            message('접수 번호 ' + result.id + ' · ' + date(result.submittedAt) + '에 접수됐어요.');
        }, 'primary');
        content.replaceChildren(element('h3', q.title + ' · ' + q.points + '점'),
            element('small', q.timeLimitMs + ' ms  /  ' + q.memoryLimitKib + ' KiB'), element('p', q.statement),
            element('h3','입력'), element('p',q.inputDescription), element('h3','출력'), element('p',q.outputDescription),
            row(language, save), editor);
    }
    paper.problems.forEach((q, index) => tabs.append(button('문제 ' + (index+1), () => problem(q))));
    problem(paper.problems[0]);
}

async function manage(item) {
    const change = async (endpoint, body, method = 'POST') => {
        await api(current() + '/' + endpoint, method, body);
        await refresh(item.id);
    };
    if (!item.scheduled) {
        panel.append(button('명단 확정 및 예약 공지', () => change('publish'), 'primary'));
        return;
    }
    const toolbar = row(button(item.released ? '공개 회수' : '결과 공개',
        () => change('release', {released:!item.released}, 'PUT'), 'primary'));
    if (!item.closedAt && !item.released) toolbar.append(button('조기 마감', () => {
        const reason = prompt('조기 마감 사유를 입력하세요. 모든 응시자의 제출이 종료됩니다.');
        if (reason) return change('close', {reason});
    }, 'quiet'));
    panel.append(toolbar);
    const [results, changes] = await Promise.all([api(current() + '/results'), api(current() + '/changes')]);
    panel.append(element('h3','응시자별 결과'), table(['학생 번호','점수','제출','마감'],results.items.map(r =>
        [r.userId,r.score ?? (r.attempts ? '채점 대기' : '미응시'), r.attempts, date(r.adjustedEndsAt)])));
    if (results.submissions.length) {
        panel.append(element('h3','제출 내역'),table(['학생','문제','판정','채점 회차','작업'],results.submissions.map(s =>
            [s.userId, s.problemId, s.verdict ?? s.status, s.attemptNo, button('재채점', () => {
                if (confirm('이 제출을 다시 채점하고 결과 공개를 회수할까요?')) return change('submissions/' + s.id + '/rejudge');
            })])));
    }
    if (!item.closedAt && !item.released) {
        panel.append(template('#adjust-form'));
        const form = $('#adjust');
        form.onsubmit = action(() => change('adjustments', {userId:Number(form.elements.user.value),
            extraMinutes:Number(form.elements.minutes.value), extraAttempts:Number(form.elements.attempts.value),
            reason:form.elements.reason.value}));
    }
    panel.append(element('h3','변경 기록'), table(['시각','작업','학생','사유'], changes.map(r =>
        [date(r.changedAt), r.action, r.userId, r.reason])));
}

const split = value => value.trim().split(/[,\s]+/).filter(Boolean);
async function openGroups() {
    panel.replaceChildren(template('#groups-form'));
    const form = $('#group-editor');
    const input = name => form.elements.namedItem(name);
    const show = g => {
        $('#link').replaceChildren();
        const accepted = new Set(g.acceptedUserIds);
        const invite = u => button('개인 초대 링크 발급', async () => {
            const response = await api(groupPath + '/' + g.id + '/invitations', 'POST', {userId:u.userId, validMinutes:1440});
            const url = element('input');
            url.readOnly = true;
            url.value = location.origin + location.pathname + '#invite=' + response.token;
            url.setAttribute('aria-label', '개인 초대 링크');
            $('#link').replaceChildren(element('p', u.name + '에게만 전달하세요. 만료 ' + date(response.expiresAt)
                + ' · 재발급하면 이전 주소는 사용할 수 없습니다.'), url);
            url.select();
        });
        $('#members').replaceChildren(element('h3', g.name + ' · 대상 ' + g.items.length + '명'),
            table(['번호', '이름', '응시 조건'], g.items.map(u => [u.userId, u.name,
                !g.inviteOnly ? '명단 확정 대상' : accepted.has(u.userId) ? '수락 완료' : invite(u)])));
    };
    const search = async after => {
        const kind = $('#kind').value;
        const params = new URLSearchParams({query:$('#query').value});
        if (after) params.set('afterId', after);
        const response = await api(directory + kind + '?' + params);
        const matches = $('#matches');
        matches.replaceChildren();
        for (const match of response.items) {
            const id = String(match.groupId ?? match.userId);
            matches.append(button(match.name + ' · ' + id + ' 추가', () => {
                const field = input(kind === 'groups' ? 'groupIds' : 'userIds');
                field.value = [...new Set([...split(field.value), id])].join(', ');
            }));
        }
        if (!response.items.length) matches.textContent = '검색 결과가 없습니다.';
        if (response.nextAfterId) matches.append(button('다음 페이지', () => search(response.nextAfterId)));
    };
    $('#search').onclick = action(() => search());
    form.onsubmit = action(async () => {
        const ids = key => split(input(key).value).map(value => {
            const id = Number(value);
            if (!Number.isSafeInteger(id) || id <= 0) throw Error('대상 번호를 확인하세요.');
            return id;
        });
        const created = await api(groupPath, 'POST', {name:input('name').value, mode:input('mode').value,
            inviteOnly:input('inviteOnly').checked, groupIds:ids('groupIds'), userIds:ids('userIds'), excludeUserIds:ids('excludeUserIds')});
        await openGroups();
        show(created);
        message('응시 그룹을 등록했어요. 시험 만들기에서 선택할 수 있습니다.');
    });
    for (const group of await api(groupPath)) {
        $('#existing').append(button(group.name + ' · ' + group.mode, async () => show(await api(groupPath + '/' + group.id))));
    }
}

async function openDraft() {
    const groups = await api(groupPath);
    if (!groups.length) { await openGroups(); message('먼저 응시 그룹을 만들어 주세요.'); return; }
    panel.replaceChildren(template('#draft-form'));
    const form = $('#exam-editor');
    const field = name => form.elements.namedItem(name).value;
    for (const g of groups) form.elements.groupId.add(new Option(g.name + ' · ' + g.id + (g.inviteOnly ? ' · 수락자만' : ''), g.id));
    function addProblem() {
        const q = template('#problem-form').querySelector('fieldset');
        function addCase() {
            const fields = element('div', undefined, 'two');
            for (const label of ['입력','기대 출력']) {
                const text = element('label', label);
                text.append(element('textarea'));
                fields.append(text);
            }
            fields.append(button('테스트 삭제', () => fields.remove(), 'quiet'));
            q.querySelector('.cases').append(fields);
        }
        q.querySelector('.add-case').onclick = action(addCase);
        q.querySelector('.remove').onclick = action(() => q.remove());
        addCase();
        $('#questions').append(q);
    }
    addProblem();
    $('#add').onclick = action(addProblem);
    form.onsubmit = action(async () => {
        const encode = text => btoa(Array.from(new TextEncoder().encode(text), byte => String.fromCharCode(byte)).join(''));
        const problems = [...form.querySelectorAll('fieldset')].map(q => {
            const value = name => q.querySelector('[name="' + name + '"]').value;
            const testCases = [...q.querySelectorAll('.cases .two')].map(pair => {
                const [input, output] = pair.querySelectorAll('textarea');
                return {inputBase64:encode(input.value), outputBase64:encode(output.value)};
            });
            return {title:value('problemTitle'), statement:value('statement'), inputDescription:value('input'),
                outputDescription:value('output'), points:Number(value('points')), timeLimitMs:Number(value('time')),
                memoryLimitKib:Number(value('memory')), testCases};
        });
        const paper = await api(examPath(), 'POST', {groupId:Number(field('groupId')), title:field('title'), notice:field('notice'),
            startsAt:new Date(field('start')).toISOString(), endsAt:new Date(field('end')).toISOString(),
            languages:split(field('languages')), attemptLimit:Number(field('limit')), problems});
        await refresh(paper.id);
        message('시험을 저장했어요. 응시자에게 알리려면 예약 공지를 선택하세요.');
    });
}
