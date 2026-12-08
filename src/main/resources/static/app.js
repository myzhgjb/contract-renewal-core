/* 合同到期续签跟踪 · 工作台前端
 * 纯原生 JS，无 CDN、无构建，离线可跑。
 */

const FLOW = [
    { key: 'TRACKING', label: '跟踪中' },
    { key: 'REMINDING', label: '预警提醒' },
    { key: 'NEGOTIATING', label: '续签洽谈' },
    { key: 'PENDING_APPROVAL', label: '续签审批' },
    { key: 'RENEWED', label: '已续签' }
];

const STATE_META = {
    TRACKING: ['gray', '跟踪中'],
    REMINDING: ['amber', '预警提醒'],
    NEGOTIATING: ['blue', '续签洽谈'],
    PENDING_APPROVAL: ['purple', '续签待审批'],
    RENEWED: ['green', '已续签'],
    EXPIRED: ['red', '已到期未续'],
    TERMINATED: ['gray', '已终止']
};

const TIER_META = {
    NONE: ['gray', '无预警', '90 天以外'],
    T90: ['blue', '90 天预警', '剩余 61-90 天'],
    T60: ['blue', '60 天预警', '剩余 31-60 天'],
    T30: ['amber', '30 天预警', '剩余 8-30 天'],
    T7: ['red', '7 天预警', '剩余 0-7 天'],
    OVERDUE: ['red', '已过期', '已过到期日']
};

const INTENT_META = {
    UNKNOWN: ['gray', '未表态'],
    POSITIVE: ['green', '明确续签'],
    UNDECIDED: ['amber', '犹豫中'],
    NEGATIVE: ['red', '不再续签']
};

const state = {
    selectedId: null,
    contracts: [],
    detail: null,
    approvals: [],
    dashboard: null
};

/* ---------------- 基础工具 ---------------- */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) throw new Error((data && data.message) || ('请求失败 ' + res.status));
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3400);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({
        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[c]);
}

function badge(text, color) {
    return `<span class="badge ${color}">${esc(text)}</span>`;
}

function money(yuan) {
    const n = Number(yuan || 0);
    return '¥' + n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function dayText(d) {
    if (d === null || d === undefined) return '--';
    if (d < 0) return '已过期 ' + Math.abs(d) + ' 天';
    return '剩余 ' + d + ' 天';
}

/* ---------------- 数据加载 ---------------- */

async function reload(preferredId = null) {
    const [dashboard, contracts, approvals] = await Promise.all([
        api('/api/dashboard'), api('/api/contracts'), api('/api/approvals')
    ]);
    state.dashboard = dashboard;
    state.contracts = contracts;
    state.approvals = approvals;

    if (preferredId && contracts.some(c => c.id === preferredId)) {
        state.selectedId = preferredId;
    } else if (!state.selectedId || !contracts.some(c => c.id === state.selectedId)) {
        const pending = contracts.find(c => c.state === 'PENDING_APPROVAL');
        const urgent = contracts.find(c => c.tier === 'T7' && c.state === 'REMINDING');
        state.selectedId = (urgent || pending || contracts[0] || {}).id || null;
    }
    if (state.selectedId) {
        await loadDetail(state.selectedId);
    } else {
        state.detail = null;
    }
    render();
}

async function loadDetail(id) {
    state.detail = await api('/api/contracts/' + encodeURIComponent(id));
}

/* ---------------- 渲染 ---------------- */

function render() {
    renderKpis();
    renderCalendar();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('todayBadge').textContent = '今天 ' + (d.today || '--');
    document.getElementById('cpBadge').textContent = '检查点 run ' + (d.checkpointRuns || 0);
    document.getElementById('listCount').textContent = (state.contracts || []).length + ' 份';
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '90 天内到期', value: d.dueWithin90 || 0, foot: '仍在流程中、尚未关闭', cls: 'warn' },
        { label: '跟进中', value: d.following || 0, foot: '提醒 + 洽谈，累计 ' + (d.totalRounds || 0) + ' 轮', cls: '' },
        { label: '续签率', value: (d.renewRate || '0.0') + '%', foot: '已续签 / 已关闭合同', cls: 'ok' },
        { label: '待审批', value: d.pendingApproval || 0, foot: '续签条款需商务总监确认', cls: 'danger' },
        { label: '已续签', value: d.renewed || 0, foot: '平均 ' + (d.avgRounds || '0.0') + ' 轮跟进', cls: 'ok' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderCalendar() {
    const list = state.contracts.slice().sort((a, b) => a.daysToExpiry - b.daysToExpiry);
    const legend = Object.keys(TIER_META).map(k => {
        const m = TIER_META[k];
        return badge(m[1], m[0]);
    }).join(' ');
    const closed = list.filter(c => c.state === 'RENEWED' || c.state === 'TERMINATED').length;
    document.getElementById('calendarSub').textContent =
        `${list.length} 份合同 · ${closed} 份已关闭 · 每格约 9 天`;

    const rows = list.map(c => {
        const tier = c.state === 'RENEWED' ? 'NONE' : c.tier;
        const days = c.daysToExpiry;
        const ratio = days < 0 ? 100 : Math.max(4, Math.min(100, (days / 90) * 100));
        return `<div class="gantt-row ${c.id === state.selectedId ? 'active' : ''}" data-id="${esc(c.id)}">
            <div class="gantt-name">${esc(c.customer)}
                <span>${esc(c.contractNo)} · ${esc(c.owner)}</span>
            </div>
            <div class="gantt-track">
                <div class="gantt-fill ${days > 90 ? 'NONE' : tier}" style="width:${ratio}%"></div>
            </div>
            <div class="gantt-days" style="color:${days < 0 ? '#dc2626' : (days <= 7 ? '#dc2626' : (days <= 30 ? '#d97706' : '#475569'))}">
                ${esc(dayText(days))}
            </div>
            ${badge(STATE_META[c.state] ? STATE_META[c.state][1] : c.state, STATE_META[c.state] ? STATE_META[c.state][0] : 'gray')}
        </div>`;
    }).join('');

    document.getElementById('gantt').innerHTML = `
        <div class="gantt-legend">${legend}<span class="chip">点击行可切换合同</span></div>
        ${rows}
        <div class="gantt-axis"><span>今天</span><span>+30 天</span><span>+60 天</span><span>+90 天</span></div>`;

    document.querySelectorAll('.gantt-row').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            await loadDetail(state.selectedId);
            render();
        });
    });
}

function renderList() {
    const box = document.getElementById('contractList');
    if (!state.contracts.length) {
        box.innerHTML = '<div class="empty">还没有合同，点右上角「一键演示」生成 6 份</div>';
        return;
    }
    box.innerHTML = state.contracts.map(c => {
        const meta = STATE_META[c.state] || ['gray', c.state];
        const tmeta = TIER_META[c.tier] || TIER_META.NONE;
        const active = c.id === state.selectedId ? ' active' : '';
        return `<div class="list-item${active}" data-id="${esc(c.id)}">
            <div class="row1">
                <span class="name">${esc(c.customer)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(c.contractNo)}</span>
                <span>${money(c.amountYuan)}</span>
                <span style="color:${c.daysToExpiry < 0 ? '#dc2626' : (c.daysToExpiry <= 7 ? '#dc2626' : '#64748b')}">${esc(dayText(c.daysToExpiry))}</span>
            </div>
            <div class="meta">
                ${badge(tmeta[1], tmeta[0])}
                <span>第 ${c.currentRound} 轮 · ${esc(c.intentLabel)}</span>
            </div>
        </div>`;
    }).join('');

    box.querySelectorAll('.list-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            await loadDetail(state.selectedId);
            render();
        });
    });
}

function renderFlow(current) {
    const idx = FLOW.findIndex(f => f.key === current);
    const branch = current === 'EXPIRED' || current === 'TERMINATED';
    return `<div class="flow">` + FLOW.map((f, i) => {
        let cls = 'flow-step';
        if (branch) {
            if (i === 0 || i === 1) cls += ' done';
            if (i === 1) cls += ' fail';
        } else {
            if (idx >= 0 && i < idx) cls += ' done';
            if (i === idx) cls += ' current';
            if (current === 'RENEWED' && i === FLOW.length - 1) cls = 'flow-step done current';
        }
        return `<div class="${cls}">
            <div class="dot">${i + 1}</div>
            <div class="lbl">${esc(f.label)}</div>
            <div class="flow-line"></div>
        </div>`;
    }).join('') + `</div>`;
}

function renderFollowUps(followUps) {
    if (!followUps || !followUps.length) {
        return '<div class="empty">还没有跟进记录，先点「补发提醒」或记录一次电话</div>';
    }
    const byRound = new Map();
    followUps.forEach(f => {
        if (!byRound.has(f.round)) byRound.set(f.round, []);
        byRound.get(f.round).push(f);
    });
    let html = '';
    for (const [round, list] of [...byRound.entries()].sort((a, b) => b[0] - a[0])) {
        html += `<div class="round-group">
            <div class="rg-head"><span>第 ${round} 轮跟进 · ${list.length} 条</span>
                <span class="chip">${esc(TIER_META[list[0].tier] ? TIER_META[list[0].tier][1] : list[0].tier)}</span></div>
            <div class="timeline" style="border-left-color:#eef2f7">` + list.map(f => `
                <div class="tl-item ${f.system ? 'hi' : 'ok'}">
                    <div class="tl-top">
                        <span class="tl-step">${esc(f.channel)}</span>
                        ${badge(INTENT_META[f.intent] ? INTENT_META[f.intent][1] : f.intent,
                                INTENT_META[f.intent] ? INTENT_META[f.intent][0] : 'gray')}
                        <span class="tl-time">${esc((f.at || '').replace('T', ' ').slice(5, 16))}</span>
                    </div>
                    <div class="tl-detail">${esc(f.result)} · ${esc(f.operator)}</div>
                </div>`).join('') + `</div></div>`;
    }
    return html;
}

function renderFollowForm(c) {
    if (c.state !== 'REMINDING' && c.state !== 'NEGOTIATING') return '';
    return `<div class="section">
        <div class="section-title">记录本轮跟进
            <span class="tag">同一轮同一渠道同一结果重复提交不会多记一条</span>
        </div>
        <div class="follow-form">
            <div class="field"><label>渠道</label>
                <select id="fuChannel">
                    <option>电话</option><option>邮件</option><option>企微</option><option>上门</option>
                </select>
            </div>
            <div class="field"><label>跟进结果</label>
                <input id="fuResult" placeholder="例如：行政确认在走内部流程"/>
            </div>
            <div class="field"><label>客户意向</label>
                <select id="fuIntent">
                    <option value="UNKNOWN">未表态</option>
                    <option value="UNDECIDED">犹豫中</option>
                    <option value="POSITIVE">明确续签</option>
                    <option value="NEGATIVE">不再续签</option>
                </select>
            </div>
            <button class="btn blue" id="btnFollow">保存跟进</button>
        </div>
    </div>`;
}

function renderApproval(c) {
    const ap = state.approvals.find(a => a.subjectId === c.id && a.decision === 'PENDING');
    if (!ap) {
        if (c.state === 'PENDING_APPROVAL') {
            return `<div class="section"><div class="hint-bar red">合同在待审批状态，但审批队列里没有对应记录，请检查审批持久化。</div></div>`;
        }
        return '';
    }
    return `<div class="section">
        <div class="approval-card">
            <div class="ac-title">🔒 续签审批门禁 ${badge('待决策', 'amber')}
                <span class="chip">审批号 ${esc(ap.approvalId)}</span>
            </div>
            <div class="ac-sum">${esc(ap.summary)}（检查点 #${ap.checkpointSeq}）</div>
            <div class="ac-actions">
                <input id="approveComment" placeholder="审批意见（可选）"/>
                <button class="btn green" id="btnApprove" data-id="${esc(ap.approvalId)}">批准并生成新合同</button>
                <button class="btn red" id="btnReject" data-id="${esc(ap.approvalId)}">驳回</button>
            </div>
        </div>
    </div>`;
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    return `<div class="timeline">` + cps.map((cp, i) => `
        <div class="tl-item ${i === cps.length - 1 ? 'hi' : ''}">
            <div class="tl-top">
                <span class="tl-step">#${cp.seq} ${esc(cp.step)}</span>
                ${badge(cp.state, 'gray')}
                <span class="tl-time">${esc((cp.createdAt || '').replace('T', ' ').slice(11, 19))}</span>
            </div>
        </div>`).join('') + `</div>`;
}

function renderAudit(events, id) {
    const list = (events || []).filter(e => e.subjectId === id);
    if (!list.length) return '<div class="empty">暂无审计记录</div>';
    return `<div class="timeline">` + list.slice().reverse().map(e => `
        <div class="tl-item ${e.result === 'ok' ? 'ok' : (e.result === 'rejected' || e.result === 'timeout' ? 'bad' : '')}">
            <div class="tl-top">
                <span class="tl-step">${esc(e.action)}</span>
                <span class="tl-time">${esc(e.actor)} · ${esc((e.at || '').replace('T', ' ').slice(11, 19))}</span>
            </div>
            <div class="tl-detail">${esc(e.detail || '')}</div>
        </div>`).join('') + `</div>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail || !state.detail.contract) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧合同查看预警档位、跟进轮次与续签审批</p></div>`;
        return;
    }
    const c = state.detail.contract;
    const cps = state.detail.checkpoints || [];
    const meta = STATE_META[c.state] || ['gray', c.state];
    const tmeta = TIER_META[c.tier] || TIER_META.NONE;
    const imeta = INTENT_META[c.intent] || INTENT_META.UNKNOWN;
    const events = (state.dashboard && state.dashboard.events) || [];

    const stateHints = {
        TRACKING: '<div class="hint-bar blue">合同尚未进入 90 天预警窗口。可以手动补发提醒，或等每日扫描自动触发。</div>',
        REMINDING: '<div class="hint-bar">已进入预警窗口。每轮只提醒一次；记录跟进后可以推进到下一轮或登记续签意向。</div>',
        NEGOTIATING: '<div class="hint-bar blue">客户已明确续签，正在洽谈条款。谈拢后提交续签审批。</div>',
        PENDING_APPROVAL: '',
        RENEWED: `<div class="hint-bar blue">续签完成：新合同 ${esc(c.newContractNo || '--')}，新到期日 ${esc(c.newContractExpiry || '--')}。</div>`,
        EXPIRED: '<div class="hint-bar red">合同已过到期日且未完成续签。若客户回心转意，可登记续签意向拉回洽谈。</div>',
        TERMINATED: `<div class="hint-bar red">合同已终止：${esc(c.terminateReason || '客户不再续约')}。</div>`
    };

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(c.customer)} ${badge(meta[1], meta[0])}</h3>
                <div class="sub">
                    <span>${esc(c.contractNo)}</span>
                    <span>${esc(c.owner)}</span>
                    <span class="money">${money(c.amountYuan)}</span>
                    <span>到期 ${esc(c.expiryDate)}</span>
                    <span style="color:${c.daysToExpiry <= 7 ? '#dc2626' : '#475569'}">${esc(dayText(c.daysToExpiry))}</span>
                </div>
            </div>
            <div class="detail-actions">
                ${badge(tmeta[1], tmeta[0])}
                ${badge('意向 ' + imeta[1], imeta[0])}
                <button class="btn" id="btnRestart">模拟进程重启</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">续签流程</div>
            ${renderFlow(c.state)}
            ${stateHints[c.state] || ''}
        </div>

        <div class="grid-3" style="margin-top:16px">
            <div class="info-box">
                <div class="k">当前预警档位</div>
                <div class="v">${esc(tmeta[1])}</div>
                <div style="margin-top:4px">${esc(tmeta[2])} · 已在第 ${c.currentRound} 轮</div>
            </div>
            <div class="info-box">
                <div class="k">跟进轮次 / 记录</div>
                <div class="v">${c.roundCount} 轮 / ${(c.followUps || []).length} 条</div>
                <div style="margin-top:4px">每轮最多一条系统提醒，避免重复骚扰</div>
            </div>
            <div class="info-box">
                <div class="k">客户意向</div>
                <div class="v">${esc(imeta[1])}</div>
                <div style="margin-top:4px">${esc(c.intentLabel)}，决定能否提交续签审批</div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">续签动作</div>
            <div class="form-actions">
                ${c.state === 'TRACKING' || c.state === 'REMINDING'
                    ? '<button class="btn" id="btnRemind">补发本轮提醒</button>' : ''}
                ${c.state === 'REMINDING' || c.state === 'NEGOTIATING'
                    ? '<button class="btn" id="btnNextRound">开启下一轮跟进</button>' : ''}
                ${c.state === 'REMINDING'
                    ? '<button class="btn green" id="btnPositive">客户明确续签</button>' : ''}
                ${c.state === 'REMINDING'
                    ? '<button class="btn red" id="btnTerminate">客户不再续约</button>' : ''}
                ${c.state === 'NEGOTIATING'
                    ? '<input id="termsInput" class="btn" style="min-width:320px;font-weight:400" value="原价续签一年" />'
                      + '<button class="btn blue" id="btnSubmit">提交续签审批</button>' : ''}
                ${c.state === 'EXPIRED'
                    ? '<button class="btn green" id="btnPositive">客户回心转意，拉回洽谈</button>' : ''}
            </div>
        </div>

        ${renderFollowForm(c)}
        ${renderApproval(c)}

        <div class="section">
            <div class="section-title">跟进时间线
                <span class="tag">${(c.followUps || []).length} 条 / ${c.roundCount} 轮</span>
            </div>
            ${renderFollowUps(c.followUps || [])}
        </div>

        <div class="grid-2" style="margin-top:18px">
            <div>
                <div class="section-title">检查点（${cps.length} 条）</div>
                ${renderCheckpoints(cps)}
            </div>
            <div>
                <div class="section-title">审计日志</div>
                ${renderAudit(events, c.id)}
            </div>
        </div>
    `;

    bindDetail(c);
}

/* ---------------- 交互 ---------------- */

function bindDetail(c) {
    const bind = (id, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener('click', fn);
    };
    const post = async (path, body) => api(path, {
        method: 'POST',
        body: body === undefined ? undefined : JSON.stringify(body)
    });

    bind('btnRemind', async () => {
        try {
            const r = await post(`/api/contracts/${encodeURIComponent(c.id)}/remind`);
            await reload(c.id);
            toast(r.sent ? '本轮提醒已发送' : r.message);
        } catch (e) { toast(e.message, true); }
    });

    bind('btnNextRound', async () => {
        try {
            await post(`/api/contracts/${encodeURIComponent(c.id)}/next-round?channel=${encodeURIComponent('电话')}&result=${encodeURIComponent('二次跟进：确认决策人')}`);
            await reload(c.id);
            toast('已开启新一轮跟进');
        } catch (e) { toast(e.message, true); }
    });

    bind('btnFollow', async () => {
        const channel = document.getElementById('fuChannel').value;
        const result = document.getElementById('fuResult').value.trim();
        const intent = document.getElementById('fuIntent').value;
        if (!result) { toast('请填写跟进结果', true); return; }
        try {
            const r = await post(`/api/contracts/${encodeURIComponent(c.id)}/follow-up`,
                { channel, result, intent, operator: '客户经理-李珂' });
            await reload(c.id);
            toast(r.duplicate ? '同一轮同一结果已记录，未重复写入' : '跟进已记录');
        } catch (e) { toast(e.message, true); }
    });

    bind('btnPositive', async () => {
        try {
            await post(`/api/contracts/${encodeURIComponent(c.id)}/intent`,
                { intent: 'POSITIVE', operator: '客户经理-李珂' });
            await reload(c.id);
            toast('已登记续签意向，进入洽谈');
        } catch (e) { toast(e.message, true); }
    });

    bind('btnTerminate', async () => {
        try {
            await post(`/api/contracts/${encodeURIComponent(c.id)}/terminate`,
                { reason: '客户明确不再续约', operator: '客户经理-李珂' });
            await reload(c.id);
            toast('合同已置为终止');
        } catch (e) { toast(e.message, true); }
    });

    bind('btnSubmit', async () => {
        const terms = (document.getElementById('termsInput') || {}).value || '原价续签一年';
        try {
            const r = await post(`/api/contracts/${encodeURIComponent(c.id)}/submit`,
                { terms, operator: '客户经理-李珂' });
            await reload(c.id);
            toast('已提交续签审批 ' + r.approval.approvalId);
        } catch (e) { toast(e.message, true); }
    });

    bind('btnApprove', async () => {
        const comment = (document.getElementById('approveComment') || {}).value || '';
        try {
            const r = await post(`/api/approvals/${document.getElementById('btnApprove').dataset.id}/approve`,
                { operator: '商务总监-王颖', comment });
            await reload(c.id);
            toast('审批通过，新合同 ' + r.newContractNo);
        } catch (e) { toast(e.message, true); }
    });

    bind('btnReject', async () => {
        const comment = (document.getElementById('approveComment') || {}).value || '折扣过低，需要重谈';
        try {
            await post(`/api/approvals/${document.getElementById('btnReject').dataset.id}/reject`,
                { operator: '商务总监-王颖', comment });
            await reload(c.id);
            toast('已驳回，回到洽谈');
        } catch (e) { toast(e.message, true); }
    });

    bind('btnRestart', async () => {
        try {
            const r = await post(`/api/contracts/${encodeURIComponent(c.id)}/restart`);
            await reload(c.id);
            toast(`已模拟重启：内存丢弃，磁盘保留 ${r.checkpointSeq} 条检查点`);
        } catch (e) { toast(e.message, true); }
    });

    bind('btnResume', async () => {
        try {
            await post(`/api/contracts/${encodeURIComponent(c.id)}/resume`);
            await reload(c.id);
            toast('已从检查点恢复');
        } catch (e) { toast(e.message, true); }
    });
}

/* ---------------- 顶栏动作 ---------------- */

document.getElementById('btnSweep').addEventListener('click', async () => {
    try {
        const r = await api('/api/sweep', { method: 'POST' });
        await reload();
        toast(`扫描完成：新提醒 ${r.reminded} 条，升级 ${r.escalated} 条，到期 ${r.expired} 条`);
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnDemo').addEventListener('click', async () => {
    const btn = document.getElementById('btnDemo');
    btn.disabled = true; btn.textContent = '生成中…';
    try {
        await api('/api/demo', { method: 'POST' });
        state.selectedId = null;
        await reload();
        toast('已生成 6 份演示合同，并跑完一轮扫描');
    } catch (e) {
        toast(e.message, true);
    } finally {
        btn.disabled = false; btn.textContent = '一键演示';
    }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        await reload();
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

/* ---------------- 启动 ---------------- */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        await reload(hashId || null);
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
