"use strict";
(() => {
  const $ = id => document.getElementById(id);
  const base = new URL("./", document.baseURI);
  let run = "", selection = null, selectionCurrent = false, retainedCommand = null, workCursor = null, timelineCursor = null;
  let generation = 0, busy = false, unconfirmed = false;
  let workObservation = null, timelineObservation = null, inspectionObservation = null;
  const labels = { RUNNING: "运行中", WAITING: "等待处理", COMPLETED: "已完成", SUCCEEDED: "已完成",
    CANCELLED: "已取消", FAILED: "已失败", UNKNOWN: "结果待核验", PENDING: "等待执行", EFFECT: "业务操作",
    WAIT: "等待响应", TIMER: "等待时间", ACTIVE: "可执行", PAUSED: "已暂停", PAUSE_REQUESTED: "正在暂停" };
  const label = value => labels[value] || value;
  const message = (value, error = false) => { $("notice").textContent = value; $("notice").className = error ? "error" : ""; };
  const path = suffix => "v1/runs/" + run + suffix;
  const commandLabel = command => "原运行 " + command.runId + "；原操作 " + command.effectId + "。";
  const object = value => value !== null && typeof value === "object" && !Array.isArray(value);
  function reconciliationResponse(data, command) {
    if (!object(data) || !object(data.run) || data.run.runId !== command.runId
      || !["RUNNABLE", "RUNNING", "WAITING", "SUCCEEDED", "FAILED", "CANCELLED"].includes(data.run.status)
      || typeof data.resultSubmitted !== "boolean") return false;
    if (data.resultSubmitted) return data.proofKind === "OPERATION_RESULT"
      && ["SUCCEEDED", "KNOWN_FAILURE"].includes(data.toolOutcome);
    return ["OPERATION_NOT_EXECUTED", "OPERATION_CONFLICT", "ATTEMPT_NOT_EXECUTED", "UNKNOWN", "UNVERIFIABLE"]
      .includes(data.proofKind) && !("toolOutcome" in data);
  }
  function errorResponse(status, data) {
    if (!object(data)) return null;
    const codes = { 400: ["INVALID_REQUEST"], 401: ["AUTHENTICATION_REQUIRED"], 403: ["ACCESS_DENIED"],
      404: ["ROUTE_NOT_FOUND", "RUN_NOT_FOUND"], 409: ["RECONCILIATION_NOT_CONFIRMED"],
      503: ["OPERATIONS_UNAVAILABLE"] };
    if (!codes[status]?.includes(data.code)) return null;
    const unknown = data.reconciliationOutcome === "UNKNOWN";
    if (!unknown && data.reconciliationOutcome !== "NOT_ATTEMPTED") return null;
    if (unknown && !["ACCESS_DENIED", "RECONCILIATION_NOT_CONFIRMED", "OPERATIONS_UNAVAILABLE"]
      .includes(data.code)) return null;
    if (!unknown && data.code === "RECONCILIATION_NOT_CONFIRMED") return null;
    if (data.nextAction !== (unknown ? "INSPECT_OR_RETRY_SAME_ORIGINAL_REQUEST"
      : "CORRECT_REQUEST_OR_AUTHORITY")) return null;
    return data;
  }
  async function api(route, body, onOriginalTransportLoss) {
    // Bound the complete HTTP observation, including the response body.
    // Ending this wait neither cancels the business operation nor proves non-admission.
    const controller = new AbortController();
    const expiresAt = Date.now() + 30_000;
    const deadline = setTimeout(() => controller.abort(), 30_000);
    try {
      const url = new URL(route, base);
      const options = { method: body === undefined ? "GET" : "POST", mode: "same-origin",
        credentials: "same-origin", cache: "no-store", redirect: onOriginalTransportLoss ? "manual" : "error", signal: controller.signal,
        headers: body === undefined ? {} : { "Content-Type": "application/json", "X-CFA-Operations": "1" },
        body: body === undefined ? undefined : JSON.stringify(body) };
      let response;
      try {
        response = await fetch(url, options);
      } catch (error) {
        // Only this server command can confirm a previously submitted original result.
        if (!onOriginalTransportLoss || url.origin !== base.origin || error?.name !== "TypeError"
            || controller.signal.aborted || Date.now() >= expiresAt) throw error;
        onOriginalTransportLoss();
        response = await fetch(url, options);
      }
      const data = await response.json().catch(error => {
        if (response.ok) throw error;
        return null;
      });
      if (!response.ok) {
        // An enterprise gateway can deny access with an HTML, empty or unrelated JSON body.
        const protocolError = errorResponse(response.status, data);
        const code = response.status === 401 ? "AUTHENTICATION_REQUIRED"
          : response.status === 403 ? "ACCESS_DENIED" : protocolError?.code;
        const descriptions = { AUTHENTICATION_REQUIRED: "登录已失效，请通过企业登录入口重新登录。",
          ACCESS_DENIED: "当前身份没有这项权限，或权限已变化。", RUN_NOT_FOUND: "未找到可访问的运行。",
          INVALID_REQUEST: "请求格式有误，请检查输入。", OPERATIONS_UNAVAILABLE: "服务暂不可用，请稍后检查当前状态。",
          RECONCILIATION_NOT_CONFIRMED: "本次核验未获确认，请检查当前状态或重试同一请求。" };
        const failure = new Error(descriptions[code] || "请求未完成，请检查当前状态。");
        // HTTP rejection alone does not establish whether the original command was attempted.
        failure.outcome = protocolError?.reconciliationOutcome; failure.code = code;
        throw failure;
      }
      return data;
    } catch (error) {
      if (controller.signal.aborted && error?.code !== "AUTHENTICATION_REQUIRED" && error?.code !== "ACCESS_DENIED") {
        throw new Error("等待响应超时，请检查当前状态。");
      }
      throw error;
    } finally {
      clearTimeout(deadline);
    }
  }
  function clearViews() {
    ++generation; selection = null; selectionCurrent = false; workCursor = null; timelineCursor = null;
    for (const id of ["summary-section", "work-section", "timeline-section", "reconcile-section"]) $(id).hidden = true;
    for (const id of ["summary", "work", "timeline", "inspection", "selection"]) $(id).replaceChildren();
    $("inspection").hidden = true; $("reason").value = ""; $("audit-context").value = "";
  }
  function accessFailure(error) {
    if (error.code === "AUTHENTICATION_REQUIRED" || error.code === "ACCESS_DENIED") {
      clearViews();
      if (retainedCommand && unconfirmed) {
        $("resolution-section").hidden = false; $("retry").hidden = false;
        $("reconcile-result").textContent = commandLabel(retainedCommand)
          + "当前授权已变化。此前尚未确认的核验请求仍已保留；恢复原运行访问权限后可重试。";
      } else resetKnownCommand();
    }
  }
  function resetKnownCommand() {
    if (!unconfirmed) {
      retainedCommand = null; $("retry").hidden = true; $("resolution-section").hidden = true;
      $("reconcile-result").textContent = "";
    }
  }
  function summary(data) {
    const list = $("summary"); list.replaceChildren();
    const values = [["运行编号", data.runId], ["运行状态", label(data.status)], ["执行状态", label(data.control)],
      ["待结清事项", data.hasUnsettledWork ? "有" : "无"], ["更新时间", data.updatedAt]];
    if (data.completedAt) values.push(["结束时间", data.completedAt]);
    if (data.errorCode) values.push(["错误类别", data.errorCode]);
    for (const [name, value] of values) { const dt = document.createElement("dt"), dd = document.createElement("dd");
      dt.textContent = name; dd.textContent = value; list.append(dt, dd); }
    $("summary-section").hidden = false;
  }
  function suspendSelection() {
    selectionCurrent = false;
    $("confirm").disabled = true;
    if (selection) {
      $("selection").textContent = "记录 " + selection.effectId + " 的当前版本尚未确认。请重新核对待处理记录，草稿已保留。";
      $("inspection").hidden = true; $("inspection").textContent = "";
    }
  }
  function showSelection() {
    selectionCurrent = true;
    $("confirm").disabled = busy || unconfirmed;
    $("selection").textContent = "记录：" + selection.effectId + "；核验版本：" + selection.reviewRevision;
  }
  async function loadWork(version, cursor) {
    suspendSelection();
    inspectionObservation = null;
    const observation = {}; workObservation = observation;
    const current = () => version === generation && workObservation === observation;
    const data = await api(path("/work"), cursor ? { cursor } : {}).catch(error => { if (current()) throw error; });
    if (!current()) return;
    const body = $("work"); body.replaceChildren();
    if (!data.items.length) { const row = document.createElement("tr"), cell = document.createElement("td");
      cell.colSpan = 4; cell.textContent = "没有待处理记录。"; row.append(cell); body.append(row); }
    for (const item of data.items) {
      const row = document.createElement("tr");
      for (const value of [label(item.kind), item.effectId || item.elementId,
        item.reviewRequired ? "等待人工核验" : label(item.status || item.kind)]) {
        const cell = document.createElement("td"); cell.textContent = value; row.append(cell);
      }
      const action = document.createElement("td");
      if (item.kind === "EFFECT" && item.reviewRequired) {
        const button = document.createElement("button"); button.type = "button"; button.textContent = "核验凭证";
        if (selection && item.effectRef === selection.effectRef && item.effectId === selection.effectId
            && item.reviewRevision === selection.reviewRevision) showSelection();
        button.addEventListener("click", () => { if (current()) choose(item); }); action.append(button);
      } else action.textContent = "按当前流程处理";
      row.append(action); body.append(row);
    }
    workCursor = data.nextCursor || null; $("more-work").hidden = !workCursor; $("work-section").hidden = false;
  }
  async function loadTimeline(version, cursor) {
    const observation = {}; timelineObservation = observation;
    const current = () => version === generation && timelineObservation === observation;
    const data = await api(path("/timeline"), cursor ? { cursor } : {}).catch(error => { if (current()) throw error; });
    if (!current()) return;
    const list = $("timeline"); if (!cursor) list.replaceChildren();
    for (const event of data.items) { const item = document.createElement("li");
      item.textContent = event.recordedAt + " · " + event.code; list.append(item); }
    timelineCursor = data.nextCursor || null; $("more-timeline").hidden = !timelineCursor;
    $("timeline-section").hidden = false;
  }
  async function refresh() {
    suspendSelection();
    const version = ++generation; message("正在读取当前状态…");
    workCursor = null; timelineCursor = null;
    $("more-work").hidden = true; $("more-timeline").hidden = true;
    try {
      const data = await api(path("")); if (version !== generation) return; summary(data);
      await Promise.all([loadWork(version, null), loadTimeline(version, null)]);
      if (version === generation) message("已读取当前状态。状态可能随业务处理继续变化。");
    } catch (error) {
      if (version === generation) { accessFailure(error); message(error.message, true); }
    }
  }
  function choose(item) {
    if (busy) return;
    // Each selection owns its inspections, including a return to the same item.
    const keepDraft = !selectionCurrent && selection?.effectRef === item.effectRef && selection.effectId === item.effectId;
    selection = { ...item }; resetKnownCommand(); showSelection();
    $("reason").disabled = unconfirmed; $("audit-context").disabled = unconfirmed;
    if (!keepDraft) { $("reason").value = ""; $("audit-context").value = ""; }
    if (unconfirmed) message("原核验请求尚未获确认，已保留在核验处理记录中。可查看其他运行；新的核验需等待原请求确认。");
    $("inspection").hidden = true; $("inspection").textContent = "";
    $("reconcile-section").hidden = false; $("reason").focus();
  }
  async function reconcile(command) {
    if (busy) return;
    let priorUnconfirmed = unconfirmed;
    busy = true; unconfirmed = true; $("confirm").disabled = true; $("retry").disabled = true;
    $("resolution-section").hidden = false;
    $("reason").disabled = true; $("audit-context").disabled = true;
    $("reconcile-result").textContent = commandLabel(command) + "正在查询原业务凭证…";
    try {
      const data = await api(command.route, command.body, () => { priorUnconfirmed = true; });
      if (!reconciliationResponse(data, command)) {
        throw new Error("无法确认核验响应，请检查当前状态或重试同一请求。");
      }
      unconfirmed = priorUnconfirmed && !data.resultSubmitted;
      if (data.resultSubmitted) {
        $("reconcile-result").textContent = "原业务结果已提交结清。原运行 " + command.runId + "：" + label(data.run.status)
          + "；原操作：" + command.effectId
          + "；工具结果：" + (data.toolOutcome || "已确认") + "。业务处理结果以原业务凭证为准。";
        $("retry").hidden = true;
      } else {
        $("reconcile-result").textContent = "当前凭证不足以结清（" + data.proofKind
          + "）。原运行 " + command.runId + " 的原操作 " + command.effectId
          + (unconfirmed ? " 此前核验是否提交仍未确认；请继续核验同一请求。" : " 保持当前状态，可处理凭证来源后重试同一请求。");
        $("retry").hidden = false;
      }
      await refresh();
    } catch (error) {
      unconfirmed = priorUnconfirmed || error.outcome !== "NOT_ATTEMPTED";
      accessFailure(error);
      message(error.message, true);
      $("reconcile-result").textContent = commandLabel(command) + error.message + (!unconfirmed
        ? " 本次尚未进入核验。" : " 本次结果尚未确认，不能据此重新发起业务操作；可刷新状态或重试同一核验请求。");
      $("retry").hidden = !unconfirmed;
    } finally {
      busy = false; $("retry").disabled = false;
      $("confirm").disabled = unconfirmed || !selectionCurrent;
      $("reason").disabled = unconfirmed; $("audit-context").disabled = unconfirmed;
    }
  }
  $("lookup").addEventListener("submit", event => {
    event.preventDefault(); if (busy) return;
    const value = $("run-id").value;
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)) {
      message("请输入完整的运行编号。", true); return;
    }
    run = value; clearViews(); resetKnownCommand();
    history.replaceState(null, "", "#run=" + run); refresh();
  });
  $("refresh").addEventListener("click", () => { if (!busy) refresh(); });
  $("more-work").addEventListener("click", () => {
    const version = generation;
    loadWork(version, workCursor).catch(error => {
      if (version === generation) { accessFailure(error); message(error.message, true); }
    });
  });
  $("more-timeline").addEventListener("click", () => {
    const version = generation;
    loadTimeline(version, timelineCursor).catch(error => {
      if (version === generation) { accessFailure(error); message(error.message, true); }
    });
  });
  $("reconcile").addEventListener("submit", event => {
    event.preventDefault(); if (!selectionCurrent || !selection || busy || unconfirmed) return;
    const body = { expectedReviewRevision: selection.reviewRevision, reason: $("reason").value };
    if ($("audit-context").value) body.auditContextId = $("audit-context").value;
    retainedCommand = Object.freeze({ route: path("/tools/" + selection.effectRef + "/reconcile"),
      body: Object.freeze(body), runId: run, effectId: selection.effectId });
    reconcile(retainedCommand);
  });
  $("retry").addEventListener("click", () => { if (retainedCommand) reconcile(retainedCommand); });
  $("inspect").addEventListener("click", async () => {
    if (!selectionCurrent || !selection || busy) return;
    const selected = selection, version = generation, observation = {}; inspectionObservation = observation;
    const current = () => version === generation && selection === selected && inspectionObservation === observation;
    $("inspection").hidden = true; $("inspection").textContent = "";
    try { const data = await api(path("/tools/" + selected.effectRef + "/inspection"));
      if (!current()) return;
      $("inspection").textContent = JSON.stringify(data, null, 2); $("inspection").hidden = false;
    } catch (error) { if (current()) { accessFailure(error); message(error.message, true); } }
  });
  const initial = new URLSearchParams(location.hash.slice(1)).get("run");
  if (initial) { $("run-id").value = initial; $("lookup").requestSubmit(); }
})();
