"use strict";

const form = document.querySelector("#grab-form");
const activityPicker = document.querySelector("#activity");
const activityDetails = document.querySelector("#activity-details");
const userIdInput = document.querySelector("#user-id");
const grabButton = document.querySelector("#grab");
const queryButton = document.querySelector("#query");
const refreshButton = document.querySelector("#refresh");
const feedback = document.querySelector("#feedback");
const message = document.querySelector("#message");
const requestIdText = document.querySelector("#request-id");

const dateFormat = new Intl.DateTimeFormat("zh-CN", {dateStyle: "medium", timeStyle: "short"});
const pollIntervalMs = 1000;
const pollLimit = 30;
const failureMessages = {
    PUBLISH_FAILED: "请求投递失败，可以重新抢券",
    PROCESSING_FAILED: "请求处理失败，可以重新抢券",
    DB_STOCK_EXHAUSTED: "库存不足，领取失败"
};
let activities = new Map();
let operation = null;
let pollTimer;
let loadingActivities = false;
let activityListError = "";

function show(text, tone = "", requestId = "") {
    feedback.dataset.tone = tone;
    message.textContent = text;
    requestIdText.textContent = requestId ? `请求编号 ${requestId}` : "";
}

function userId() {
    const value = userIdInput.value;
    // ID 一直使用字符串，避免 JavaScript Number 丢失 64 位整数精度。
    return /^[1-9][0-9]{0,18}$/.test(value)
        && (value.length < 19 || value <= "9223372036854775807") ? value : "";
}

function updateControls() {
    const activity = activities.get(activityPicker.value);
    const canQuery = Boolean(activity && userId() && !loadingActivities && !operation);
    grabButton.disabled = !(canQuery && activity.status === "ACTIVE" && activity.ready);
    queryButton.disabled = !canQuery;
    if (activityListError) {
        activityDetails.textContent = activityListError;
    } else if (activity) {
        const status = activity.status === "NOT_STARTED" ? "未开始" : "进行中";
        const window = `${dateFormat.format(new Date(activity.startTime))} 至 ${dateFormat.format(new Date(activity.endTime))}`;
        activityDetails.textContent = `${status}${activity.ready ? "" : " · 库存未就绪"} · ${window}`;
    } else {
        activityDetails.textContent = "";
    }
}

function stopOperation() {
    clearTimeout(pollTimer);
    operation?.abort();
    operation = null;
}

function resetSelection() {
    stopOperation();
    updateControls();
    show("请选择活动并输入用户 ID");
}

async function api(url, options = {}) {
    const timeout = AbortSignal.timeout(5000);
    const signal = options.signal ? AbortSignal.any([options.signal, timeout]) : timeout;
    const response = await fetch(url, {...options, signal, cache: "no-store"});
    return response.json();
}

async function loadActivities() {
    const selected = activityPicker.value;
    loadingActivities = true;
    activityListError = "";
    activityPicker.disabled = true;
    refreshButton.disabled = true;
    updateControls();
    try {
        const response = await api("/api/activities");
        if (response.code !== "OK") {
            activityListError = response.message;
            return;
        }
        activities = new Map(response.data.map(activity => [activity.activityId, activity]));
        activityPicker.replaceChildren(new Option(activities.size ? "请选择活动" : "暂无未结束活动", ""));
        for (const activity of activities.values()) {
            activityPicker.add(new Option(activity.name, activity.activityId));
        }
        activityPicker.value = activities.has(selected) ? selected : "";
    } catch {
        activityListError = "活动加载失败，请点击刷新活动重试";
    } finally {
        loadingActivities = false;
        refreshButton.disabled = false;
        activityPicker.disabled = activities.size === 0;
        updateControls();
    }
}

function complete(current, text, tone, requestId) {
    if (current !== operation) return;
    stopOperation();
    show(text, tone, requestId);
    updateControls();
}

function schedulePoll(current, query, attempts, requestId) {
    if (attempts >= pollLimit) {
        complete(current, "请求仍未确认，请稍后点击查询结果", "", requestId);
        return;
    }
    pollTimer = setTimeout(() => queryResult(current, query, attempts + 1, requestId), pollIntervalMs);
}

function handleResult(current, query, response, attempts, requestId) {
    if (current !== operation) return;
    const result = response.data;
    if (response.code === "ALREADY_CLAIMED") {
        complete(current, response.message, "success", result?.requestId);
    } else if (result?.status === "PENDING") {
        show("排队中，正在查询领取结果…", "", result.requestId);
        schedulePoll(current, query, attempts, result.requestId);
    } else if (result?.status === "SUCCESS") {
        complete(current, "领取成功", "success", result.requestId);
    } else if (result?.status === "FAILED") {
        complete(current, failureMessages[result.failureReason] || "领取失败", "error", result.requestId);
    } else if (response.code === "SERVICE_UNAVAILABLE" && requestId) {
        show("暂时无法确认领取结果，正在重试…", "", requestId);
        schedulePoll(current, query, attempts, requestId);
    } else {
        complete(current, response.message, "error");
        if (["ACTIVITY_NOT_STARTED", "ACTIVITY_ENDED", "ACTIVITY_NOT_READY"].includes(response.code)) {
            void loadActivities();
        }
    }
}

async function queryResult(current, query, attempts = 0, requestId = "") {
    try {
        const response = await api(`/api/coupons/result?${query}`, {signal: current.signal});
        handleResult(current, query, response, attempts, requestId);
    } catch {
        if (current !== operation) return;
        if (requestId) {
            show("查询连接失败，正在重试…", "", requestId);
            schedulePoll(current, query, attempts, requestId);
        } else {
            complete(current, "查询失败，请稍后重试", "error");
        }
    }
}

async function startRequest(grab) {
    if (grab ? grabButton.disabled : queryButton.disabled) return;
    const identity = {activityId: activityPicker.value, userId: userId()};
    const query = new URLSearchParams(identity);
    const current = new AbortController();
    operation = current;
    updateControls();
    show(grab ? "正在提交抢券请求…" : "正在查询领取结果…");
    if (!grab) {
        await queryResult(current, query);
        return;
    }
    try {
        const response = await api("/api/coupons/grab", {
            method: "POST",
            headers: {"Content-Type": "application/json"},
            body: JSON.stringify(identity),
            signal: current.signal
        });
        handleResult(current, query, response, 0);
    } catch {
        complete(current, "提交结果未知，请先点击查询结果", "error");
    }
}

form.addEventListener("submit", event => {
    event.preventDefault();
    void startRequest(true);
});
queryButton.addEventListener("click", () => void startRequest(false));
refreshButton.addEventListener("click", () => void loadActivities());
activityPicker.addEventListener("change", resetSelection);
userIdInput.addEventListener("input", resetSelection);
void loadActivities();
