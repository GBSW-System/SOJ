"use strict";

const element = (id) => document.getElementById(id);
const state = {
    token: "", problem: null, generation: 0, selection: 0, selected: null, versions: [], versionCursor: null,
    chatOpen: false, messageCursor: null
};

function status(id, message, error = false) {
    const target = element(id);
    target.textContent = message;
    target.dataset.error = error;
}

async function api(path, {method = "GET", token = state.token, data} = {}) {
    const headers = new Headers({Accept: "application/json"});
    if (token) headers.set("Authorization", `Bearer ${token}`);
    if (data !== undefined) headers.set("Content-Type", "application/json");
    const response = await fetch(`.${path}`, {
        method, headers, cache: "no-store", body: data === undefined ? undefined : JSON.stringify(data)
    });
    const result = await response.json().catch(() => null);
    if (!response.ok) {
        const message = response.status === 401 ? "위임 토큰을 다시 발급해 연결하세요."
            : result?.code === "AI_CHAT_UNAVAILABLE" ? "현재 AI 제공자를 사용할 수 없습니다."
            : result?.detail || result?.code || `요청에 실패했습니다 (${response.status}).`;
        throw new Error(message);
    }
    return result;
}

function updateControls() {
    const available = Boolean(state.token && state.problem);
    const enabled = {
        "submit-solution": available, "reload-versions": available, "more-versions": available,
        "open-chat": available, "older-messages": available, "send-question": available,
        "request-feedback": available && Boolean(state.selected?.decompositionStrategy.trim())
            && !state.selected?.strategyFeedback
    };
    for (const [id, active] of Object.entries(enabled)) {
        element(id).disabled = !active || element(id).dataset.busy === "true";
    }
}

async function action(button, statusId, work) {
    const generation = state.generation;
    button.dataset.busy = "true";
    button.disabled = true;
    try {
        await work(() => generation === state.generation);
    } catch (error) {
        if (generation === state.generation) status(statusId, error.message, true);
    } finally {
        delete button.dataset.busy;
        button.disabled = false;
        updateControls();
    }
}

function resetPrivateView() {
    state.selected = null;
    state.versions = [];
    state.versionCursor = null;
    state.chatOpen = false;
    state.messageCursor = null;
    element("messages").replaceChildren();
    element("older-messages").hidden = true;
    element("question").value = "";
    element("consent").checked = false;
    element("feedback-consent").checked = false;
    renderVersions();
    renderVersionDetail();
    for (const id of ["versions-status", "chat-status", "submission-status"]) status(id, "");
    updateControls();
}

function showProblem(problem) {
    state.problem = problem;
    element("problem-number").textContent = `문제 ${problem.id} · 게시 버전 ${problem.revision}`;
    element("problem-title").textContent = problem.title;
    element("problem-statement").textContent = problem.statement;
    element("input-description").textContent = problem.inputDescription;
    element("output-description").textContent = problem.outputDescription;
    element("chat-path").textContent = `폴더 0 / 채팅 ${problem.id}`;
    element("language").replaceChildren(...problem.languages.map((code) => new Option(code, code)));
    element("examples").hidden = !problem.examples.length;
    element("example-list").replaceChildren(...problem.examples.map((example) => {
        const block = document.createElement("div");
        block.className = "example";
        for (const [name, value] of [["입력", example.input], ["출력", example.output]]) {
            const label = document.createElement("h4");
            label.textContent = name;
            const text = document.createElement("pre");
            text.textContent = value;
            block.append(label, text);
        }
        if (example.explanation) {
            const explanation = document.createElement("p");
            explanation.textContent = example.explanation;
            block.append(explanation);
        }
        return block;
    }));
    element("hints").hidden = !problem.hints.length;
    element("hint-list").replaceChildren(...problem.hints.map((hint) => {
        const item = document.createElement("li");
        item.textContent = hint;
        return item;
    }));
    element("problem-workspace").hidden = false;
    updateControls();
}

function openProblem(id) {
    if (!Number.isSafeInteger(id) || id < 1) {
        status("workspace-status", "올바른 양의 문제 번호를 입력하세요.", true);
        return;
    }
    state.generation += 1;
    state.problem = null;
    element("problem-workspace").hidden = true;
    element("strategy").value = "";
    element("source").value = "";
    resetPrivateView();
    action(element("open-problem").querySelector("button"), "workspace-status", async (current) => {
        status("workspace-status", "문제를 불러오는 중입니다.");
        const problem = await api(`/problems/${id}`, {token: ""});
        if (!current()) return;
        showProblem(problem);
        const url = new URL(location.href);
        url.searchParams.set("problemId", String(id));
        history.replaceState(null, "", url);
        status("workspace-status", "");
        if (state.token) refreshVersions();
    });
}

function solutionUrl() {
    return `/problems/${state.problem.id}/solution-versions`;
}

function chatUrl() {
    return `/chat/ai-folders/0/sessions/${state.problem.id}`;
}

function renderVersions() {
    element("versions").replaceChildren(...state.versions.map((item) => {
        const row = document.createElement("li");
        const button = document.createElement("button");
        button.type = "button";
        button.dataset.version = item.version;
        button.setAttribute("aria-pressed", String(state.selected?.version === item.version));
        button.textContent = `버전 ${item.version} · 제출 ${item.submissionId} · ${item.language}`;
        row.append(button);
        return row;
    }));
    element("more-versions").hidden = state.versionCursor === null;
}

function renderVersionDetail() {
    const item = state.selected;
    element("version-detail").hidden = !item;
    element("saved-material").disabled = !item;
    element("saved-material").textContent = item ? `제출 버전 ${item.version}의 전략과 소스 코드` : "선택한 제출 버전";
    if (!item) {
        element("chat-material").value = "draft";
        for (const id of ["saved-strategy", "saved-source", "feedback-text"]) element(id).textContent = "";
        return;
    }
    element("version-title").textContent = `버전 ${item.version} · 문제 게시 버전 ${item.problemRevision}`;
    element("saved-strategy").textContent = item.decompositionStrategy || "저장된 전략이 없습니다.";
    element("saved-source").textContent = item.sourceCode;
    const reviewed = item.strategyFeedback;
    element("feedback-result").hidden = !reviewed;
    element("request-feedback").hidden = Boolean(reviewed);
    element("feedback-consent-label").hidden = Boolean(reviewed) || !item.decompositionStrategy.trim();
    status("feedback-status", item.decompositionStrategy.trim() || reviewed ? "" : "전략을 적어 제출한 버전에서 피드백을 받을 수 있습니다.");
    if (reviewed) {
        element("feedback-score").textContent = `${reviewed.score}/100`;
        element("feedback-meter").value = reviewed.score;
        element("feedback-text").textContent = reviewed.feedback;
    }
    updateControls();
}

async function loadVersions(current, before = null) {
    const after = before === null ? "" : `&beforeVersion=${before}`;
    const page = await api(`${solutionUrl()}?limit=10${after}`);
    if (!current()) return;
    state.versions = before === null ? page.items : [...state.versions, ...page.items];
    state.versionCursor = page.nextBeforeVersion;
    renderVersions();
    status("versions-status", state.versions.length ? "" : "아직 제출한 버전이 없습니다.");
}

function refreshVersions() {
    action(element("reload-versions"), "versions-status", (current) => loadVersions(current));
}

async function selectVersion(number, current) {
    const selection = ++state.selection;
    const item = await api(`${solutionUrl()}/${number}`);
    if (!current() || state.selection !== selection) return;
    state.selected = item;
    element("feedback-consent").checked = false;
    renderVersions();
    renderVersionDetail();
}

function messageRow(message) {
    const row = document.createElement("li");
    row.dataset.author = message.author;
    const author = document.createElement("strong");
    author.textContent = message.author === "USER" ? "나" : "AI";
    const text = document.createElement("p");
    text.textContent = message.content;
    row.append(author, text);
    return row;
}

async function loadMessages(current, older = false) {
    const url = chatUrl();
    if (!state.chatOpen) await api(url, {method: "POST"});
    if (!current()) return;
    const page = await api(`${url}/messages${older ? `?beforeId=${state.messageCursor}` : ""}`);
    if (!current()) return;
    state.chatOpen = true;
    state.messageCursor = page.nextBeforeId;
    element("older-messages").hidden = state.messageCursor === null;
    const messages = element("messages");
    const rows = page.messages.map(messageRow);
    if (older) messages.prepend(...rows);
    else messages.replaceChildren(...rows);
    if (!older) messages.scrollTop = messages.scrollHeight;
    status("chat-status", messages.children.length ? "" : "아직 대화가 없습니다.");
}

element("open-problem").addEventListener("submit", (event) => {
    event.preventDefault();
    openProblem(element("problem-id").valueAsNumber);
});

element("connect").addEventListener("submit", (event) => {
    event.preventDefault();
    const token = element("token").value.trim();
    const button = event.currentTarget.querySelector("button");
    action(button, "connection-status", async () => {
        await api("/chat/ai-folders", {token});
        state.generation += 1;
        state.token = token;
        element("token").value = "";
        resetPrivateView();
        status("connection-status", "SOJ 계정에 연결했습니다.");
        if (state.problem) refreshVersions();
        else if (element("problem-id").value) openProblem(element("problem-id").valueAsNumber);
    });
});

element("submission").addEventListener("submit", (event) => {
    event.preventDefault();
    action(element("submit-solution"), "submission-status", async (current) => {
        status("submission-status", "제출을 접수하는 중입니다.");
        const saved = await api("/submissions", {method: "POST", data: {
            problemId: state.problem.id, language: element("language").value,
            decompositionStrategy: element("strategy").value, sourceCode: element("source").value
        }});
        if (!current()) return;
        status("submission-status", `제출 ${saved.id} · 버전 ${saved.solutionVersion}을 저장했습니다.`);
        refreshVersions();
        await selectVersion(saved.solutionVersion, current);
    });
});

element("reload-versions").addEventListener("click", refreshVersions);
element("more-versions").addEventListener("click", (event) => {
    action(event.currentTarget, "versions-status", (current) => loadVersions(current, state.versionCursor));
});
element("versions").addEventListener("click", (event) => {
    const button = event.target.closest("button[data-version]");
    if (button) action(button, "versions-status", (current) => selectVersion(Number(button.dataset.version), current));
});
element("copy-version").addEventListener("click", () => {
    if (!state.selected) return;
    element("strategy").value = state.selected.decompositionStrategy;
    element("source").value = state.selected.sourceCode;
    if (state.problem.languages.includes(state.selected.language)) element("language").value = state.selected.language;
    element("strategy").focus();
});

element("request-feedback").addEventListener("click", (event) => {
    if (!element("feedback-consent").checked) {
        status("feedback-status", "AI 제공자 전송에 동의한 다음 요청하세요.", true);
        return;
    }
    const version = state.selected.version;
    action(event.currentTarget, "feedback-status", async (current) => {
        status("feedback-status", "저장된 전략을 검토하는 중입니다.");
        const result = await api(`${solutionUrl()}/${version}/strategy-feedback`, {method: "POST", data: {allowExternalProcessing: true}});
        if (!current() || state.selected?.version !== version) return;
        state.selected.strategyFeedback = result;
        renderVersionDetail();
    });
});

element("open-chat").addEventListener("click", (event) => action(event.currentTarget, "chat-status", loadMessages));
element("older-messages").addEventListener("click", (event) => {
    action(event.currentTarget, "chat-status", (current) => loadMessages(current, true));
});
element("ask").addEventListener("submit", (event) => {
    event.preventDefault();
    if (!element("consent").checked) {
        status("chat-status", "AI 제공자 전송에 동의한 다음 질문하세요.", true);
        return;
    }
    const question = element("question");
    const data = {content: question.value, allowExternalProcessing: true};
    if (element("chat-material").value === "saved" && state.selected) data.solutionVersion = state.selected.version;
    if (element("chat-material").value === "draft") {
        data.decompositionStrategy = element("strategy").value;
        data.sourceCode = element("source").value;
    }
    action(element("send-question"), "chat-status", async (current) => {
        status("chat-status", "답변을 기다리는 중입니다.");
        const url = chatUrl();
        if (!state.chatOpen) await api(url, {method: "POST"});
        if (!current()) return;
        await api(`${url}/ai-turns`, {method: "POST", data});
        if (!current()) return;
        state.chatOpen = true;
        if (question.value === data.content) question.value = "";
        await loadMessages(current);
    });
});

const initial = new URLSearchParams(location.search).get("problemId");
if (initial) {
    element("problem-id").value = initial;
    openProblem(element("problem-id").valueAsNumber);
}
