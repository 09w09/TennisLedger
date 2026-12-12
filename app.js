(() => {
  "use strict";

  const TRANSACTION_PAGE_SIZE = 100;
  const MAX_CENTS = 99_999_999_999_999;
  const integerFormat = new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 0 });
  const store = window.Capacitor?.Plugins?.TennisLedger;

  const state = {
    currentLedger: null,
    members: [],
    transactions: [],
    transactionsHasMore: false,
    detailRequestId: 0,
    detailReady: false,
    detailMutationPending: false,
    createPending: false,
    dataPending: false,
    webImportRequestId: null,
    nextWebImportRequestId: Date.now(),
    pendingMember: null,
    deletingMember: null,
    ledgerListRequestId: 0,
    adjustingMember: null,
    toastTimer: null
  };

  const $ = (id) => document.getElementById(id);

  const views = {
    app: $("app-view"),
    ledgerList: $("ledger-list-view"),
    ledgerDetail: $("ledger-detail-view")
  };

  function showLedgerView(viewName) {
    const detailOpen = viewName === "detail";
    views.ledgerList.classList.toggle("hidden", detailOpen);
    views.ledgerDetail.classList.toggle("hidden", !detailOpen);
    views.app.classList.toggle("detail-open", detailOpen);
  }

  function setButtonBusy(button, busy, busyText = "处理中…") {
    if (!button) return;
    if (busy) {
      button.dataset.originalText = button.textContent;
      button.dataset.busy = "true";
      button.textContent = busyText;
      button.disabled = true;
    } else {
      button.textContent = button.dataset.originalText || button.textContent;
      delete button.dataset.busy;
      button.disabled = false;
    }
  }

  function showToast(message, type = "success") {
    const toast = $("toast");
    toast.textContent = message;
    toast.classList.toggle("error", type === "error");
    toast.classList.remove("hidden");

    if (state.toastTimer) window.clearTimeout(state.toastTimer);
    state.toastTimer = window.setTimeout(() => toast.classList.add("hidden"), 3200);
  }

  function parseCents(value) {
    const text = value.trim();
    if (!/^(?:\d+(?:\.\d{0,2})?|\.\d{1,2})$/.test(text)) return null;
    const [yuan, fraction = ""] = text.split(".");
    const cents = BigInt(yuan || "0") * 100n + BigInt(fraction.padEnd(2, "0"));
    return cents <= BigInt(MAX_CENTS) ? Number(cents) : null;
  }

  function formatMoney(value, withSymbol = true) {
    const cents = BigInt(value);
    const absolute = cents < 0n ? -cents : cents;
    const yuan = integerFormat.format(absolute / 100n);
    const fraction = String(absolute % 100n).padStart(2, "0");
    return `${withSymbol ? "¥" : ""}${cents < 0n ? "-" : ""}${yuan}.${fraction}`;
  }

  function formatSignedAmount(cents) {
    return `${cents > 0 ? "+" : ""}${formatMoney(cents, false)}`;
  }

  function formatSummaryAmount(value) {
    const cents = BigInt(value);
    const yuan = cents / 100n;
    const fraction = String(cents % 100n).padStart(2, "0").replace(/0+$/, "");
    return fraction ? `${yuan}.${fraction}` : String(yuan);
  }

  function formatDate(value) {
    return new Intl.DateTimeFormat("zh-CN", {
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      hour12: false
    }).format(new Date(value));
  }

  function totalBalance() {
    return state.members.reduce((sum, member) => sum + BigInt(member.balance_cents), 0n);
  }

  function syncDetailControls() {
    const disabled = !state.detailReady || state.detailMutationPending;
    const controls = [
      $("copy-summary-button"),
      $("load-more-transactions-button"),
      $("rename-ledger-button"),
      $("delete-ledger-button"),
      $("add-member-form").querySelector("button[type='submit']")
    ];
    controls.forEach((button) => {
      button.disabled = disabled || button.dataset.busy === "true";
    });
    const deleteMemberButton = $("delete-member-button");
    deleteMemberButton.disabled =
      disabled || state.members.length === 0 || deleteMemberButton.dataset.busy === "true";
    $("member-list").querySelectorAll("button").forEach((button) => {
      button.disabled = disabled || button.dataset.busy === "true";
    });
  }

  function setDetailMutationPending(pending) {
    state.detailMutationPending = pending;
    $("back-button").disabled = pending;
    $("data-menu-button").disabled = pending;
    $("web-import-menu-button").disabled = pending;
    syncDetailControls();
  }

  function setDetailStatus(message = "", type = "loading") {
    const status = $("ledger-detail-status");
    state.detailReady = type === "ready";
    status.textContent = message;
    status.classList.toggle("hidden", !message);
    status.classList.toggle("error", type === "error");
    syncDetailControls();
  }

  function normalizeError(error) {
    return error?.message || String(error || "未知错误");
  }

  function setFormError(id, message = "") {
    const element = $(id);
    element.textContent = message;
    element.classList.toggle("hidden", !message);
  }

  function createTextElement(tag, className, text) {
    const el = document.createElement(tag);
    if (className) el.className = className;
    el.textContent = text;
    return el;
  }

  function createLedgerCard(ledger) {
    const card = document.createElement("article");
    card.className = "ledger-card";
    card.dataset.ledgerId = ledger.id;

    const title = createTextElement("h3", "", ledger.name);
    const meta = createTextElement("div", "ledger-card-meta", `创建于 ${formatDate(ledger.created_at)}`);
    const openButton = createTextElement("button", "primary", "进入账本");
    openButton.type = "button";
    openButton.addEventListener("click", () => openLedger(ledger));
    const actions = document.createElement("div");
    actions.className = "ledger-card-actions";
    actions.append(openButton);

    const textGroup = document.createElement("div");
    textGroup.append(title, meta);
    card.append(textGroup, actions);
    return card;
  }

  function renderLedgers(ledgers) {
    const list = $("ledger-list");
    list.replaceChildren();
    $("ledger-empty").classList.toggle("hidden", ledgers.length !== 0);
    $("ledger-empty-description").textContent = "在上方输入名称并创建第一个账本。";
    ledgers.forEach((ledger) => list.append(createLedgerCard(ledger)));
  }

  function setLedgerListStatus(message = "", error = false) {
    const status = $("ledger-list-status");
    $("ledger-list-message").textContent = message;
    $("ledger-list-retry-button").classList.toggle("hidden", !error);
    status.classList.toggle("error", error);
    status.classList.toggle("hidden", !message);
  }

  async function refreshLedgerList({ clear = false } = {}) {
    const requestId = ++state.ledgerListRequestId;
    if (clear) $("ledger-list").replaceChildren();
    $("ledger-empty").classList.add("hidden");
    setLedgerListStatus("正在加载账本…");

    try {
      const { ledgers } = await store.listLedgers();
      if (requestId !== state.ledgerListRequestId) return null;
      renderLedgers(ledgers);
      setLedgerListStatus();
      return true;
    } catch (error) {
      if (requestId !== state.ledgerListRequestId) return null;
      setLedgerListStatus(`账本列表加载失败。${normalizeError(error)}`, true);
      return false;
    }
  }

  async function showLedgerList({ force = false, clear = false } = {}) {
    if (state.detailMutationPending && !force) return null;
    state.detailRequestId += 1;
    state.currentLedger = null;
    state.members = [];
    state.transactions = [];
    state.transactionsHasMore = false;
    state.detailReady = false;
    $("page-title").textContent = "账本管理";
    showLedgerView("list");
    return refreshLedgerList({ clear });
  }

  async function handleCreateLedger(event) {
    event.preventDefault();
    if (state.createPending || state.dataPending) return;
    const form = event.currentTarget;
    const button = form.querySelector("button[type='submit']");
    const name = $("ledger-name").value.trim();
    if (!name) return;

    state.createPending = true;
    $("data-menu-button").disabled = true;
    $("web-import-menu-button").disabled = true;
    setButtonBusy(button, true, "创建中…");
    try {
      await store.createLedger({ name });
      $("ledger-name").value = "";
      const refreshed = await refreshLedgerList();
      showToast(refreshed ? "账本已创建。" : "账本已创建，请重试加载账本列表。", refreshed ? "success" : "error");
    } catch (error) {
      showToast(normalizeError(error), "error");
    } finally {
      state.createPending = false;
      $("data-menu-button").disabled = false;
      $("web-import-menu-button").disabled = false;
      setButtonBusy(button, false);
    }
  }

  function setRenameLedgerError(message = "") {
    const error = $("rename-ledger-error");
    error.textContent = message;
    error.classList.toggle("hidden", !message);
  }

  function updateRenameLedgerConfirmation() {
    const newName = $("rename-ledger-name").value.trim();
    $("rename-ledger-submit-button").disabled =
      !state.currentLedger ||
      !newName ||
      newName.length > 60 ||
      newName === state.currentLedger.name ||
      state.detailMutationPending;
  }

  function openRenameLedgerDialog() {
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;
    $("rename-ledger-current-name").textContent = state.currentLedger.name;
    $("rename-ledger-name").value = state.currentLedger.name;
    setRenameLedgerError();
    updateRenameLedgerConfirmation();
    $("rename-ledger-dialog").showModal();
    window.setTimeout(() => $("rename-ledger-name").select(), 0);
  }

  function closeRenameLedgerDialog() {
    if (state.detailMutationPending) return;
    $("rename-ledger-form").reset();
    setRenameLedgerError();
    $("rename-ledger-dialog").close();
  }

  async function handleRenameLedger(event) {
    event.preventDefault();
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;
    const ledgerId = state.currentLedger.id;
    const newName = $("rename-ledger-name").value.trim();
    if (!newName || newName.length > 60) {
      setRenameLedgerError("账本名称必须是 1 到 60 个字符。");
      return;
    }
    if (newName === state.currentLedger.name) {
      setRenameLedgerError("新名称与当前名称相同。");
      updateRenameLedgerConfirmation();
      return;
    }

    const button = $("rename-ledger-submit-button");
    setButtonBusy(button, true, "修改中…");
    setDetailMutationPending(true);
    $("rename-ledger-name").disabled = true;
    $("rename-ledger-close-button").disabled = true;
    $("rename-ledger-cancel-button").disabled = true;
    setRenameLedgerError();
    try {
      const { ledger } = await store.renameLedger({ ledgerId, name: newName });

      if (state.currentLedger?.id === ledgerId) {
        const savedName = ledger.name;
        state.currentLedger.name = savedName;
        const card = $("ledger-list").querySelector(`[data-ledger-id="${ledgerId}"]`);
        if (card) card.replaceWith(createLedgerCard(state.currentLedger));
        $("page-title").textContent = savedName;
        $("ledger-title").textContent = savedName;
        $("rename-ledger-dialog").close();
        showToast("账本名称已修改。", "success");
      }
    } catch (error) {
      setRenameLedgerError(normalizeError(error));
    } finally {
      setButtonBusy(button, false);
      $("rename-ledger-name").disabled = false;
      $("rename-ledger-close-button").disabled = false;
      $("rename-ledger-cancel-button").disabled = false;
      setDetailMutationPending(false);
      if ($("rename-ledger-dialog").open) updateRenameLedgerConfirmation();
    }
  }

  async function openLedger(ledger) {
    if (state.createPending || state.dataPending) return;
    state.currentLedger = ledger;
    state.members = [];
    state.transactions = [];
    state.transactionsHasMore = false;
    state.deletingMember = null;
    setDetailStatus("正在加载账本数据…");
    $("member-name").value = "";
    $("member-balance").value = "0";
    $("page-title").textContent = ledger.name;
    $("ledger-title").textContent = ledger.name;
    showLedgerView("detail");
    renderMembers();
    renderTransactions();
    await refreshLedgerDetail();
  }

  function renderMembers() {
    const list = $("member-list");
    list.replaceChildren();
    $("member-empty").classList.toggle("hidden", !state.detailReady || state.members.length !== 0);

    $("total-balance").textContent = state.detailReady ? formatMoney(totalBalance()) : "—";

    state.members.forEach((member, index) => {
      const row = document.createElement("div");
      row.className = "member-row";

      const nameWrap = document.createElement("div");
      nameWrap.className = "member-identity";
      const rank = createTextElement("span", "member-rank", String(index + 1).padStart(2, "0"));
      const name = createTextElement("span", "member-name", member.name);
      nameWrap.append(rank, name);

      const balance = createTextElement("div", "member-balance", formatMoney(member.balance_cents));
      const adjustButton = createTextElement("button", "ghost", "调整余额");
      adjustButton.type = "button";
      adjustButton.disabled = !state.detailReady || state.detailMutationPending;
      adjustButton.addEventListener("click", () => openAdjustDialog(member));
      row.append(nameWrap, balance, adjustButton);
      list.append(row);
    });
  }

  function openTransactionNote(note) {
    $("transaction-note-text").textContent = note;
    $("transaction-note-dialog").showModal();
  }

  function renderTransactions() {
    const tbody = $("transaction-list");
    tbody.replaceChildren();
    $("transaction-empty").classList.toggle("hidden", !state.detailReady || state.transactions.length !== 0);
    $("load-more-transactions-button").classList.toggle("hidden", !state.detailReady || !state.transactionsHasMore);

    state.transactions.forEach((tx) => {
      const row = document.createElement("tr");
      const amount = tx.amount_cents;
      const values = [
        formatDate(tx.created_at),
        tx.member_name,
        formatSignedAmount(amount),
        formatMoney(tx.balance_before_cents, false),
        formatMoney(tx.balance_after_cents, false)
      ];

      values.forEach((value, index) => {
        const cell = document.createElement("td");
        cell.textContent = value;
        if (index === 2) cell.className = amount >= 0 ? "amount-positive" : "amount-negative";
        row.append(cell);
      });

      const noteCell = createTextElement("td", "note-cell", tx.note ? "" : "—");
      if (tx.note) {
        const noteButton = createTextElement("button", "transaction-note-button", tx.note);
        noteButton.type = "button";
        noteButton.setAttribute("aria-label", "查看完整备注");
        noteButton.addEventListener("click", () => openTransactionNote(tx.note));
        noteCell.append(noteButton);
      }
      row.append(noteCell);
      tbody.append(row);
    });
  }

  async function fetchTransactions(ledgerId, beforeId) {
    const { transactions } = await store.listTransactions({
      ledgerId,
      beforeId,
      limit: TRANSACTION_PAGE_SIZE + 1
    });
    return {
      items: transactions.slice(0, TRANSACTION_PAGE_SIZE),
      hasMore: transactions.length > TRANSACTION_PAGE_SIZE
    };
  }

  async function refreshLedgerDetail() {
    const ledgerId = state.currentLedger?.id;
    if (!ledgerId) return null;

    const requestId = ++state.detailRequestId;
    setDetailStatus("正在加载账本数据…");
    try {
      const [{ members }, transactionPage] = await Promise.all([
        store.listMembers({ ledgerId }),
        fetchTransactions(ledgerId)
      ]);

      if (requestId !== state.detailRequestId || state.currentLedger?.id !== ledgerId) return null;
      state.members = members;
      state.transactions = transactionPage.items;
      state.transactionsHasMore = transactionPage.hasMore;
      setDetailStatus("", "ready");
      renderMembers();
      renderTransactions();
      return true;
    } catch (error) {
      if (requestId === state.detailRequestId) {
        setDetailStatus("账本数据加载失败。请返回列表后重新进入。", "error");
        showToast(normalizeError(error), "error");
      }
      return false;
    }
  }

  async function handleLoadMoreTransactions() {
    const ledgerId = state.currentLedger?.id;
    const button = $("load-more-transactions-button");
    if (!ledgerId || !state.detailReady || state.detailMutationPending ||
        !state.transactionsHasMore || button.disabled) return;

    const requestId = state.detailRequestId;
    setButtonBusy(button, true, "加载中…");
    syncDetailControls();

    try {
      const oldestId = state.transactions.at(-1)?.id ?? null;
      const transactionPage = await fetchTransactions(ledgerId, oldestId);
      if (requestId !== state.detailRequestId || state.currentLedger?.id !== ledgerId) return;

      const existingIds = new Set(state.transactions.map((transaction) => transaction.id));
      state.transactions.push(...transactionPage.items.filter((transaction) => !existingIds.has(transaction.id)));
      state.transactionsHasMore = transactionPage.hasMore;
      renderTransactions();
    } catch (error) {
      if (requestId === state.detailRequestId) showToast(normalizeError(error), "error");
    } finally {
      setButtonBusy(button, false);
      syncDetailControls();
    }
  }

  function setAddMemberConfirmError(message = "") {
    const error = $("add-member-confirm-error");
    error.textContent = message;
    error.classList.toggle("hidden", !message);
  }

  function openAddMemberConfirmation(event) {
    event.preventDefault();
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;

    const name = $("member-name").value.trim();
    const initialCents = parseCents($("member-balance").value);
    if (!name) return;
    if (initialCents === null) {
      showToast("请输入有效的初始余额，最多保留两位小数。", "error");
      return;
    }

    state.pendingMember = {
      ledgerId: state.currentLedger.id,
      name,
      initialCents
    };
    $("confirm-member-name").textContent = name;
    $("confirm-member-balance").textContent = formatMoney(initialCents);
    setAddMemberConfirmError();
    $("add-member-dialog").showModal();
  }

  function closeAddMemberConfirmation() {
    if (state.detailMutationPending) return;
    state.pendingMember = null;
    setAddMemberConfirmError();
    $("add-member-dialog").close();
  }

  async function handleAddMember(event) {
    event.preventDefault();
    const pendingMember = state.pendingMember;
    if (
      !pendingMember ||
      !state.currentLedger ||
      pendingMember.ledgerId !== state.currentLedger.id ||
      !state.detailReady ||
      state.detailMutationPending
    ) return;

    const { ledgerId, name, initialCents } = pendingMember;
    const button = $("add-member-confirm-submit-button");

    setButtonBusy(button, true, "添加中…");
    setDetailMutationPending(true);
    $("add-member-confirm-close-button").disabled = true;
    $("add-member-confirm-cancel-button").disabled = true;
    setAddMemberConfirmError();
    try {
      await store.addMember({ ledgerId, name, initialCents });

      if (state.currentLedger?.id === ledgerId) {
        $("member-name").value = "";
        $("member-balance").value = "0";
        state.pendingMember = null;
        $("add-member-dialog").close();
        const refreshed = await refreshLedgerDetail();
        if (state.currentLedger?.id === ledgerId && refreshed !== null) {
          showToast(refreshed ? "用户已添加。" : "用户已添加，但页面刷新失败，请勿重复提交，并重新进入账本。", refreshed ? "success" : "error");
        }
      }
    } catch (error) {
      setAddMemberConfirmError(normalizeError(error));
    } finally {
      setButtonBusy(button, false);
      $("add-member-confirm-close-button").disabled = false;
      $("add-member-confirm-cancel-button").disabled = false;
      setDetailMutationPending(false);
    }
  }

  function openAdjustDialog(member) {
    if (!state.detailReady || state.detailMutationPending || member.ledger_id !== state.currentLedger?.id) return;
    state.adjustingMember = member;
    $("adjust-member-name").textContent = member.name;
    $("adjust-current-balance").textContent = formatMoney(member.balance_cents);
    $("adjust-direction").value = "subtract";
    $("adjust-amount").value = "";
    $("adjust-note").value = "";
    setFormError("adjust-error");
    updateAdjustPreview();
    $("adjust-dialog").showModal();
    window.setTimeout(() => $("adjust-amount").focus(), 0);
  }

  function closeAdjustDialog() {
    if (state.detailMutationPending) return;
    state.adjustingMember = null;
    $("adjust-dialog").close();
  }

  function setAdjustFieldsDisabled(disabled) {
    [
      "adjust-close-button", "adjust-cancel-button", "adjust-direction", "adjust-amount", "adjust-note"
    ].forEach((id) => { $(id).disabled = disabled; });
  }

  function readAdjustment(member) {
    const magnitude = parseCents($("adjust-amount").value);
    if (magnitude === null || magnitude === 0) return null;
    const amountCents = $("adjust-direction").value === "add" ? magnitude : -magnitude;
    return { amountCents, nextBalance: member.balance_cents + amountCents };
  }

  function updateAdjustPreview() {
    const preview = $("adjust-next-balance");
    const container = preview.closest(".adjust-preview");
    const submitButton = $("adjust-submit-button");
    const adjustment = state.adjustingMember && readAdjustment(state.adjustingMember);
    container.classList.remove("negative");
    submitButton.disabled = true;

    if (!adjustment) {
      preview.textContent = $("adjust-amount").value
        ? "请输入大于 0 的金额，最多保留两位小数。"
        : "—";
      return;
    }

    const { amountCents, nextBalance } = adjustment;
    if (nextBalance < 0 || nextBalance > MAX_CENTS) {
      preview.textContent = nextBalance < 0
        ? "无法保存，余额不能低于 ¥0.00"
        : `无法保存，余额不能超过 ${formatMoney(MAX_CENTS)}`;
      container.classList.add("negative");
      return;
    }

    preview.textContent = `${formatMoney(nextBalance)}（${formatSignedAmount(amountCents)}）`;
    submitButton.disabled = state.detailMutationPending;
  }

  async function handleAdjustBalance(event) {
    event.preventDefault();
    const member = state.adjustingMember;
    if (!member || !state.detailReady || state.detailMutationPending) return;
    const ledgerId = member.ledger_id;

    const adjustment = readAdjustment(member);
    if (!adjustment || adjustment.nextBalance < 0 || adjustment.nextBalance > MAX_CENTS) {
      updateAdjustPreview();
      return;
    }
    const { amountCents } = adjustment;
    const note = $("adjust-note").value.trim();

    const button = $("adjust-submit-button");
    setButtonBusy(button, true, "保存中…");
    setDetailMutationPending(true);
    setAdjustFieldsDisabled(true);
    setFormError("adjust-error");
    try {
      await store.adjustBalance({ ledgerId, memberId: member.id, amountCents, note });

      if (state.currentLedger?.id === ledgerId) {
        if (state.adjustingMember?.id === member.id) $("adjust-dialog").close();
        const refreshed = await refreshLedgerDetail();
        if (state.currentLedger?.id === ledgerId && refreshed !== null) {
          showToast(
            refreshed ? `${member.name} 的余额已更新。` : "余额已更新，但页面刷新失败，请勿重复提交，并重新进入账本。",
            refreshed ? "success" : "error"
          );
        }
      }
    } catch (error) {
      setFormError("adjust-error", normalizeError(error));
    } finally {
      setButtonBusy(button, false);
      setAdjustFieldsDisabled(false);
      setDetailMutationPending(false);
      if ($("adjust-dialog").open) updateAdjustPreview();
    }
  }

  function setDeleteMemberError(message = "") {
    const error = $("delete-member-error");
    error.textContent = message;
    error.classList.toggle("hidden", !message);
  }

  function getSelectedDeleteMember() {
    const memberId = $("delete-member-select").value;
    return state.members.find((member) => String(member.id) === memberId) || null;
  }

  function confirmationText(name) {
    return name.replace(/\r\n?/g, "\n");
  }

  function updateDeleteMemberConfirmation() {
    const member = getSelectedDeleteMember();
    const confirmInput = $("delete-member-confirm-name");
    state.deletingMember = member;
    $("delete-member-name").textContent = member?.name || "—";
    $("delete-member-balance").textContent = member ? formatMoney(member.balance_cents) : "—";
    confirmInput.disabled = !member || state.detailMutationPending;
    confirmInput.placeholder = member ? confirmationText(member.name) : "请先选择用户";
    $("delete-member-submit-button").disabled =
      !member || confirmInput.value !== confirmationText(member.name) || state.detailMutationPending;
  }

  function handleDeleteMemberSelection() {
    $("delete-member-confirm-name").value = "";
    setDeleteMemberError();
    updateDeleteMemberConfirmation();
    if (state.deletingMember) window.setTimeout(() => $("delete-member-confirm-name").focus(), 0);
  }

  function openDeleteMemberDialog() {
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;
    if (state.members.length === 0) {
      showToast("当前账本没有可删除的用户。", "error");
      return;
    }

    const select = $("delete-member-select");
    select.replaceChildren();
    const placeholder = document.createElement("option");
    placeholder.value = "";
    placeholder.textContent = "请选择用户";
    placeholder.disabled = true;
    placeholder.selected = true;
    select.append(placeholder);
    state.members.forEach((member) => {
      const option = document.createElement("option");
      option.value = String(member.id);
      option.textContent = `${member.name}（${formatMoney(member.balance_cents)}）`;
      select.append(option);
    });

    state.deletingMember = null;
    $("delete-member-confirm-name").value = "";
    setDeleteMemberError();
    updateDeleteMemberConfirmation();
    $("delete-member-dialog").showModal();
    window.setTimeout(() => select.focus(), 0);
  }

  function closeDeleteMemberDialog() {
    if (state.detailMutationPending) return;
    state.deletingMember = null;
    $("delete-member-form").reset();
    setDeleteMemberError();
    $("delete-member-dialog").close();
  }

  async function handleDeleteMember(event) {
    event.preventDefault();
    const member = getSelectedDeleteMember();
    if (!member || !state.currentLedger || !state.detailReady || state.detailMutationPending) return;
    const ledgerId = state.currentLedger.id;
    const confirmName = $("delete-member-confirm-name").value;
    if (member.ledger_id !== ledgerId || confirmName !== confirmationText(member.name)) {
      setDeleteMemberError("请输入完整且完全一致的用户姓名。");
      updateDeleteMemberConfirmation();
      return;
    }

    const button = $("delete-member-submit-button");
    setButtonBusy(button, true, "删除中…");
    setDetailMutationPending(true);
    $("delete-member-select").disabled = true;
    $("delete-member-confirm-name").disabled = true;
    $("delete-member-close-button").disabled = true;
    $("delete-member-cancel-button").disabled = true;
    setDeleteMemberError();
    try {
      await store.deleteMember({ ledgerId, memberId: member.id, name: member.name });

      if (state.currentLedger?.id === ledgerId) {
        state.deletingMember = null;
        $("delete-member-dialog").close();
        const refreshed = await refreshLedgerDetail();
        if (state.currentLedger?.id === ledgerId && refreshed !== null) {
          showToast(
            refreshed
              ? `${member.name} 已删除，历史操作记录仍保留。`
              : "用户已删除，但页面刷新失败，请勿重复提交，并重新进入账本。",
            refreshed ? "success" : "error"
          );
        }
      }
    } catch (error) {
      setDeleteMemberError(normalizeError(error));
    } finally {
      setButtonBusy(button, false);
      $("delete-member-select").disabled = false;
      $("delete-member-close-button").disabled = false;
      $("delete-member-cancel-button").disabled = false;
      setDetailMutationPending(false);
      if ($("delete-member-dialog").open) updateDeleteMemberConfirmation();
    }
  }

  function updateDeleteConfirmation() {
    const matches = Boolean(
      state.currentLedger && $("delete-confirm-name").value === confirmationText(state.currentLedger.name)
    );
    $("delete-submit-button").disabled = !matches || state.detailMutationPending;
  }

  function openDeleteDialog() {
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;
    $("delete-ledger-name").textContent = state.currentLedger.name;
    $("delete-confirm-name").value = "";
    $("delete-confirm-name").placeholder = confirmationText(state.currentLedger.name);
    setFormError("delete-error");
    updateDeleteConfirmation();
    $("delete-dialog").showModal();
    window.setTimeout(() => $("delete-confirm-name").focus(), 0);
  }

  function closeDeleteDialog() {
    if (state.detailMutationPending) return;
    $("delete-dialog").close();
  }

  async function handleDeleteLedger(event) {
    event.preventDefault();
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;
    const ledgerId = state.currentLedger.id;
    const name = state.currentLedger.name;
    if ($("delete-confirm-name").value !== confirmationText(name)) {
      setFormError("delete-error", "请输入完整且完全一致的账本名称。");
      updateDeleteConfirmation();
      return;
    }

    const button = $("delete-submit-button");
    setButtonBusy(button, true, "删除中…");
    setDetailMutationPending(true);
    $("delete-close-button").disabled = true;
    $("delete-cancel-button").disabled = true;
    $("delete-confirm-name").disabled = true;
    setFormError("delete-error");
    try {
      await store.deleteLedger({ ledgerId, name });

      if (state.currentLedger?.id === ledgerId) {
        $("delete-dialog").close();
        $("ledger-list").querySelector(`[data-ledger-id="${ledgerId}"]`)?.remove();
        const refreshed = await showLedgerList({ force: true });
        showToast(refreshed ? "账本已删除。" : "账本已删除，请重试加载账本列表。", refreshed ? "success" : "error");
      } else if (!state.currentLedger) {
        await refreshLedgerList({ clear: true });
      }
    } catch (error) {
      setFormError("delete-error", normalizeError(error));
    } finally {
      setButtonBusy(button, false);
      $("delete-close-button").disabled = false;
      $("delete-cancel-button").disabled = false;
      $("delete-confirm-name").disabled = false;
      setDetailMutationPending(false);
      updateDeleteConfirmation();
    }
  }

  async function handleCopySummary() {
    if (!state.currentLedger || !state.detailReady || state.detailMutationPending) return;

    const lines = ["本群账单列表汇总："];
    state.members.forEach((member) => {
      lines.push(`${member.name}账单汇总：${formatSummaryAmount(member.balance_cents)}`);
    });
    lines.push("======");
    lines.push(`总账单汇总：${formatSummaryAmount(totalBalance())}`);

    try {
      await store.copyText({ text: lines.join("\n") });
      showToast("汇总已复制到剪贴板。", "success");
    } catch (error) {
      showToast(normalizeError(error), "error");
    }
  }

  function setDataStatus(status, message = "", error = false) {
    status.textContent = message;
    status.classList.toggle("hidden", !message);
    status.classList.toggle("form-error", error);
  }

  function showImportConfirmation(confirming) {
    $("data-options").classList.toggle("hidden", confirming);
    $("backup-import-confirmation").classList.toggle("hidden", !confirming);
    setDataStatus($("data-status"));
    const focusButton = confirming ? "backup-import-cancel-button" : "backup-import-button";
    $(focusButton).focus();
  }

  function openDataDialog() {
    if (state.createPending || state.detailMutationPending || state.dataPending) return;
    $("transactions-export-option").classList.toggle("hidden", !state.currentLedger);
    showImportConfirmation(false);
    $("data-dialog").showModal();
  }

  async function runDataOperation(button, busyText, operation) {
    if (state.dataPending) return;
    state.dataPending = true;
    const dialog = button.closest("dialog");
    const status = dialog.querySelector(".data-status");
    const controls = dialog.querySelectorAll("button, input");
    setDataStatus(status);
    controls.forEach((control) => { control.disabled = true; });
    setButtonBusy(button, true, busyText);
    try {
      await operation();
    } catch (error) {
      setDataStatus(status, normalizeError(error), true);
    } finally {
      state.dataPending = false;
      setButtonBusy(button, false);
      controls.forEach((control) => { control.disabled = false; });
    }
  }

  async function handleBackupExport(event) {
    await runDataOperation(event.currentTarget, "正在保存备份…", async () => {
      const result = await store.exportBackup();
      if (!result.cancelled) setDataStatus($("data-status"), "JSON 备份已保存。");
    });
  }

  async function handleTransactionsExport(event) {
    const ledgerId = state.currentLedger?.id;
    if (!ledgerId) return;
    await runDataOperation(event.currentTarget, "正在导出流水…", async () => {
      const result = await store.exportTransactions({ ledgerId });
      if (!result.cancelled) setDataStatus($("data-status"), "CSV 流水已导出。");
    });
  }

  function formatImportCounts(result) {
    return `${result.activeLedgers} 个可用账本、${result.deletedLedgers} 个已删除账本、${result.members} 位用户、${result.transactions} 条流水`;
  }

  async function finishImport(dialog, result, message) {
    $("ledger-name").value = "";
    const refreshed = await showLedgerList({ force: true });
    dialog.close();
    if (refreshed && result.activeLedgers === 0 && result.deletedLedgers > 0 && !$("ledger-empty").classList.contains("hidden")) {
      $("ledger-empty-description").textContent = `已导入 ${result.deletedLedgers} 个已删除账本，列表只显示可用账本。`;
    }
    const completed = `${message}，共 ${formatImportCounts(result)}。`;
    showToast(refreshed ? completed : `${completed} 请重试加载账本列表。`, refreshed ? "success" : "error");
  }

  async function handleBackupImport(event) {
    await runDataOperation(event.currentTarget, "正在导入账本…", async () => {
      const result = await store.importBackup();
      if (!result.cancelled) await finishImport($("data-dialog"), result, "备份账本已导入");
    });
  }

  function showWebImportPreview(result) {
    $("web-import-form").classList.toggle("hidden", Boolean(result));
    $("web-import-preview").classList.toggle("hidden", !result);
    $("web-import-preview-counts").textContent = result ? `已读取 ${formatImportCounts(result)}。` : "";
  }

  function resetWebImportDialog() {
    $("web-import-form").reset();
    setWebImportReading(false);
    setDataStatus($("web-import-status"));
    showWebImportPreview(null);
  }

  function setWebImportReading(reading) {
    $("web-import-email").disabled = reading;
    $("web-import-password").disabled = reading;
    setButtonBusy($("web-import-read-button"), reading, "正在读取网页版账本…");
  }

  function openWebImportDialog() {
    if (state.createPending || state.detailMutationPending || state.dataPending) return;
    resetWebImportDialog();
    $("web-import-dialog").showModal();
    $("web-import-email").focus();
  }

  function closeWebImportDialog() {
    if (state.dataPending) return;
    const requestId = state.webImportRequestId;
    state.webImportRequestId = null;
    resetWebImportDialog();
    $("web-import-dialog").close();
    if (requestId !== null) void store.discardWebImport({ requestId }).catch(() => {});
  }

  async function handlePrepareWebImport(event) {
    event.preventDefault();
    if (state.dataPending || state.webImportRequestId !== null) return;
    const email = $("web-import-email").value.trim();
    const passwordInput = $("web-import-password");
    const password = passwordInput.value;
    passwordInput.value = "";
    const requestId = ++state.nextWebImportRequestId;
    state.webImportRequestId = requestId;
    setDataStatus($("web-import-status"));
    setWebImportReading(true);

    let result;
    try {
      result = await store.prepareWebImport({ email, password, requestId });
    } catch (error) {
      if (state.webImportRequestId !== requestId) return;
      setDataStatus($("web-import-status"), normalizeError(error), true);
    }
    if (state.webImportRequestId !== requestId) return;
    setWebImportReading(false);
    if (!result || result.cancelled) {
      state.webImportRequestId = null;
      passwordInput.focus();
      return;
    }
    $("web-import-form").reset();
    showWebImportPreview(result);
    $("web-import-preview-counts").focus();
  }

  async function handleApplyWebImport(event) {
    const requestId = state.webImportRequestId;
    if (requestId === null || $("web-import-preview").classList.contains("hidden")) return;
    await runDataOperation(event.currentTarget, "正在导入账本…", async () => {
      try {
        const result = await store.applyWebImport({ requestId });
        state.webImportRequestId = null;
        resetWebImportDialog();
        await finishImport($("web-import-dialog"), result, "网页版账本已导入");
      } catch (error) {
        state.webImportRequestId = null;
        showWebImportPreview(null);
        throw error;
      }
    });
  }

  function handleNativeBack(event) {
    if (state.detailMutationPending || state.createPending || state.dataPending) {
      event.preventDefault();
      return;
    }
    const dialog = document.querySelector("dialog[open]");
    if (dialog) {
      event.preventDefault();
      if (dialog.dispatchEvent(new Event("cancel", { cancelable: true }))) dialog.close();
      return;
    }
    const menu = document.querySelector(".actions-menu[open]");
    if (menu) {
      event.preventDefault();
      menu.open = false;
      menu.querySelector("summary").focus();
      return;
    }
    if (state.currentLedger) {
      event.preventDefault();
      showLedgerList();
    }
  }

  async function openDatabase() {
    const status = $("startup-status");
    const retry = $("startup-retry-button");
    retry.classList.add("hidden");
    status.textContent = "正在打开本地账本…";
    if (!store) {
      status.textContent = "无法打开本地账本。请在 TennisLedger Android 应用中打开本地账本。";
      retry.classList.remove("hidden");
    } else if (await refreshLedgerList()) {
      views.app.classList.remove("hidden");
      $("startup-view").classList.add("hidden");
    } else {
      status.textContent = $("ledger-list-message").textContent;
      retry.classList.remove("hidden");
    }
  }

  function bindEvents() {
    document.addEventListener("tennisledger-native-back", handleNativeBack);
    $("startup-retry-button").addEventListener("click", openDatabase);
    $("ledger-list-retry-button").addEventListener("click", () => refreshLedgerList());
    $("transaction-note-close-button").addEventListener("click", () => $("transaction-note-dialog").close());
    $("data-menu-button").addEventListener("click", openDataDialog);
    $("data-close-button").addEventListener("click", () => $("data-dialog").close());
    $("data-dialog").addEventListener("cancel", (event) => {
      if (state.dataPending) event.preventDefault();
    });
    $("backup-export-button").addEventListener("click", handleBackupExport);
    $("backup-import-button").addEventListener("click", () => showImportConfirmation(true));
    $("backup-import-cancel-button").addEventListener("click", () => showImportConfirmation(false));
    $("backup-import-confirm-button").addEventListener("click", handleBackupImport);
    $("transactions-export-button").addEventListener("click", handleTransactionsExport);
    $("web-import-menu-button").addEventListener("click", openWebImportDialog);
    $("web-import-form").addEventListener("submit", handlePrepareWebImport);
    $("web-import-apply-button").addEventListener("click", handleApplyWebImport);
    $("web-import-close-button").addEventListener("click", closeWebImportDialog);
    $("web-import-cancel-button").addEventListener("click", closeWebImportDialog);
    $("web-import-preview-cancel-button").addEventListener("click", closeWebImportDialog);
    $("web-import-dialog").addEventListener("cancel", (event) => {
      event.preventDefault();
      closeWebImportDialog();
    });
    $("create-ledger-form").addEventListener("submit", handleCreateLedger);
    $("back-button").addEventListener("click", () => showLedgerList());
    $("rename-ledger-button").addEventListener("click", openRenameLedgerDialog);
    $("rename-ledger-form").addEventListener("submit", handleRenameLedger);
    $("rename-ledger-name").addEventListener("input", () => {
      setRenameLedgerError();
      updateRenameLedgerConfirmation();
    });
    $("rename-ledger-close-button").addEventListener("click", closeRenameLedgerDialog);
    $("rename-ledger-cancel-button").addEventListener("click", closeRenameLedgerDialog);
    $("rename-ledger-dialog").addEventListener("cancel", (event) => {
      if (state.detailMutationPending) event.preventDefault();
    });
    $("rename-ledger-dialog").addEventListener("close", () => {
      if (!state.detailMutationPending) {
        $("rename-ledger-form").reset();
        setRenameLedgerError();
      }
    });
    $("add-member-form").addEventListener("submit", openAddMemberConfirmation);
    $("add-member-confirm-form").addEventListener("submit", handleAddMember);
    $("add-member-confirm-close-button").addEventListener("click", closeAddMemberConfirmation);
    $("add-member-confirm-cancel-button").addEventListener("click", closeAddMemberConfirmation);
    $("add-member-dialog").addEventListener("cancel", (event) => {
      if (state.detailMutationPending) {
        event.preventDefault();
      } else {
        state.pendingMember = null;
      }
    });
    $("add-member-dialog").addEventListener("close", () => {
      if (!state.detailMutationPending) {
        state.pendingMember = null;
        setAddMemberConfirmError();
      }
    });
    $("delete-ledger-button").addEventListener("click", openDeleteDialog);
    $("delete-member-button").addEventListener("click", openDeleteMemberDialog);
    $("delete-member-form").addEventListener("submit", handleDeleteMember);
    $("delete-member-select").addEventListener("change", handleDeleteMemberSelection);
    $("delete-member-confirm-name").addEventListener("input", () => {
      setDeleteMemberError();
      updateDeleteMemberConfirmation();
    });
    $("delete-member-close-button").addEventListener("click", closeDeleteMemberDialog);
    $("delete-member-cancel-button").addEventListener("click", closeDeleteMemberDialog);
    $("delete-member-dialog").addEventListener("cancel", (event) => {
      if (state.detailMutationPending) event.preventDefault();
    });
    $("delete-member-dialog").addEventListener("close", () => {
      if (!state.detailMutationPending) {
        state.deletingMember = null;
        $("delete-member-form").reset();
        setDeleteMemberError();
      }
    });
    $("copy-summary-button").addEventListener("click", handleCopySummary);
    $("load-more-transactions-button").addEventListener("click", handleLoadMoreTransactions);
    $("adjust-form").addEventListener("submit", handleAdjustBalance);
    $("adjust-direction").addEventListener("change", updateAdjustPreview);
    $("adjust-amount").addEventListener("input", updateAdjustPreview);
    $("adjust-close-button").addEventListener("click", closeAdjustDialog);
    $("adjust-cancel-button").addEventListener("click", closeAdjustDialog);
    $("adjust-dialog").addEventListener("cancel", (event) => {
      if (state.detailMutationPending) event.preventDefault();
    });
    $("adjust-dialog").addEventListener("close", () => {
      state.adjustingMember = null;
    });
    $("delete-form").addEventListener("submit", handleDeleteLedger);
    $("delete-confirm-name").addEventListener("input", () => {
      setFormError("delete-error");
      updateDeleteConfirmation();
    });
    $("delete-close-button").addEventListener("click", closeDeleteDialog);
    $("delete-cancel-button").addEventListener("click", closeDeleteDialog);
    $("delete-dialog").addEventListener("cancel", (event) => {
      if (state.detailMutationPending) event.preventDefault();
    });
  }

  bindEvents();
  openDatabase();
})();
