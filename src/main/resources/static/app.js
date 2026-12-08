/* 退货退款审批工作台 · 原生 JS，无框架、无 CDN */

const STATE_META = {
    APPLIED: ['gray', '已申请'],
    REVIEWING: ['amber', '审批中'],
    APPROVED: ['blue', '待退款'],
    REFUNDING: ['blue', '退款中'],
    REFUNDED: ['green', '已退款'],
    REJECTED: ['red', '已驳回']
};

const ROLES = { 1: '客服主管', 2: '财务专员', 3: '财务经理' };

const state = { selectedId: null, refunds: [], detail: null, dashboard: null };

/* ------------------------------ 工具 ------------------------------ */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) { throw new Error((data && data.message) || ('请求失败 ' + res.status)); }
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3800);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
}

function badge(text, color) { return `<span class="badge ${color}">${esc(text)}</span>`; }
function money(v) { return '¥' + Number(v || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }); }
function clock(iso) { return iso ? String(iso).replace('T', ' ').slice(11, 19) : ''; }

/* ------------------------------ 数据 ------------------------------ */

async function reload(keep = true, preferred = null) {
    const [dashboard, refunds] = await Promise.all([api('/api/dashboard'), api('/api/refunds')]);
    state.dashboard = dashboard;
    state.refunds = refunds;

    if (preferred && refunds.some(r => r.returnNo === preferred)) {
        state.selectedId = preferred;
    } else if (!keep || !state.selectedId || !refunds.some(r => r.returnNo === state.selectedId)) {
        const need = refunds.find(r => r.state === 'REVIEWING')
            || refunds.find(r => r.state === 'APPROVED')
            || (refunds.length ? refunds[0] : null);
        state.selectedId = need ? need.returnNo : null;
    }
    state.detail = state.selectedId ? await api('/api/refunds/' + encodeURIComponent(state.selectedId)) : null;
    render();
}

/* ------------------------------ 渲染 ------------------------------ */

function render() {
    renderKpis();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('escalateBadge').textContent = '超时升级 ' + (d.escalateAfterSeconds || 0) + 's';
    document.getElementById('cpBadge').textContent = '检查点 run ' + (d.checkpointRuns || 0) + ' · 审批流水 ' + (d.journalDecisions || 0);
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '退货单', value: d.total || 0, foot: '全渠道退货申请', cls: '' },
        { label: '审批中', value: d.reviewing || 0, foot: '超时自动加一级', cls: 'warn' },
        { label: '待退款', value: d.approved || 0, foot: '审批通过等待打款', cls: 'warn' },
        { label: '已退款', value: d.refunded || 0, foot: '累计 ' + money(d.refundedYuan), cls: 'ok' },
        { label: '已升级 / 驳回', value: (d.escalated || 0) + ' / ' + (d.rejected || 0), foot: '升级不放行，只加一级', cls: 'bad' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderList() {
    const box = document.getElementById('refundList');
    if (!state.refunds.length) {
        box.innerHTML = '<div class="empty">暂无退货单，点右上角「一键造演示单」</div>';
        return;
    }
    box.innerHTML = state.refunds.map(r => {
        const meta = STATE_META[r.state] || ['gray', r.state];
        const active = r.returnNo === state.selectedId ? ' active' : '';
        return `
        <div class="order-item${active}" data-id="${esc(r.returnNo)}">
            <div class="row1">
                <span class="name">${esc(r.skuName)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(r.returnNo)}</span>
                <span>${money(r.amountYuan)}</span>
                <span>${r.requiredLevels} 级审批</span>
                ${r.escalated ? '<span style="color:#d97706">已升级</span>' : ''}
            </div>
        </div>`;
    }).join('');
    box.querySelectorAll('.order-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            state.detail = await api('/api/refunds/' + encodeURIComponent(state.selectedId));
            render();
        });
    });
}

function renderChain(r) {
    const nodes = [1, 2, 3].map(level => {
        const rec = (r.approvals || []).find(a => a.level === level && a.decision === 'APPROVED');
        const rejected = (r.approvals || []).find(a => a.level === level && a.decision === 'REJECTED');
        const required = level <= r.requiredLevels;
        let cls = 'chain-node';
        let stateText = '不需要';
        let opLine = '本级无需审批';
        if (rejected) {
            cls += ' done';
            stateText = '已驳回';
            opLine = esc(rejected.operator) + ' · ' + clock(rejected.at);
        } else if (rec) {
            cls += ' done';
            stateText = '已通过';
            opLine = esc(rec.operator) + ' · ' + clock(rec.at);
        } else if (required && level === r.currentLevel && r.state === 'REVIEWING') {
            cls += ' now';
            stateText = '待审批';
            opLine = '当前审批人：' + ROLES[level];
        } else if (required) {
            stateText = '待审批';
            opLine = '等待上一级';
        } else {
            cls += ' skip';
        }
        return `<div class="${cls}">
            <div class="cn-role">L${level} ${esc(ROLES[level])}</div>
            <div class="cn-meta">${esc(stateText)}${required ? '' : '（金额未达本级）'}</div>
            <div class="cn-op">${opLine}</div>
        </div>`;
    }).join('');
    return `<div class="chain">${nodes}</div>`;
}

function renderTier(r) {
    const rows = [
        { level: 1, role: '客服主管', range: '金额 < ¥200', need: 1 },
        { level: 2, role: '财务专员', range: '¥200 ≤ 金额 < ¥2000', need: 2 },
        { level: 3, role: '财务经理', range: '金额 ≥ ¥2000', need: 3 }
    ];
    return `<table class="tier-table">
        <thead><tr><th>级别</th><th>审批角色</th><th>金额区间</th><th>本单</th></tr></thead>
        <tbody>` + rows.map(x => `
            <tr class="${r.requiredLevels === x.need ? 'active' : ''}">
                <td>L${x.level}</td>
                <td>${esc(x.role)}</td>
                <td>${esc(x.range)}</td>
                <td>${r.requiredLevels === x.need ? badge('命中本单规则', 'blue') : '—'}</td>
            </tr>`).join('') + `</tbody></table>`;
}

function renderRefundProgress(r) {
    const nodes = ['APPROVED', 'REFUNDING', 'REFUNDED'];
    const labels = { APPROVED: '待退款', REFUNDING: '退款中', REFUNDED: '已退款' };
    const idx = nodes.indexOf(r.state === 'REFUNDED' ? 'REFUNDED' : (r.state === 'REFUNDING' ? 'REFUNDING' : 'APPROVED'));
    return `<div class="refund-progress">` + nodes.map((n, i) => {
        let cls = 'rp-node';
        if (r.state === 'REFUNDED') cls += ' done';
        else if (i === idx) cls += r.lastRefundError ? ' bad' : ' now';
        else if (i < idx) cls += ' done';
        return `<span class="${cls}">${esc(labels[n])}</span>` + (i < nodes.length - 1 ? '<span class="rp-arrow">→</span>' : '');
    }).join('') + `</div>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail || !state.detail.refund) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧退货单查看审批链路与退款幂等演示</p></div>`;
        return;
    }
    const d = state.detail;
    const r = d.refund;
    const meta = STATE_META[r.state] || ['gray', r.state];

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(r.skuName)} <span style="font-size:13px;color:#64748b;font-weight:500">× ${r.qty}</span></h3>
                <div class="sub">
                    <span>${esc(r.returnNo)}</span>
                    <span>原单 ${esc(r.orderNo)}</span>
                    <span>${esc(r.customer)} · ${esc(r.reason)}</span>
                    <span>第 ${r.cpSeq} 帧检查点</span>
                </div>
            </div>
            <div class="detail-actions">
                ${badge(meta[1], meta[0])}
                ${r.escalated ? badge('已超时升级', 'amber') : ''}
                <button class="btn blue" id="btnReview" ${r.state === 'APPLIED' ? '' : 'disabled'}>进入审批</button>
                <button class="btn green" id="btnApprove" ${r.state === 'REVIEWING' ? '' : 'disabled'}>通过本级</button>
                <button class="btn red" id="btnReject" ${['APPLIED', 'REVIEWING'].includes(r.state) ? '' : 'disabled'}>驳回</button>
                <button class="btn" id="btnCrash">模拟崩溃</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">审批链路（需 ${r.requiredLevels} 级，已批 ${r.approvals.filter(a => a.decision === 'APPROVED').length} 级）</div>
            ${renderChain(r)}
        </div>

        <div class="section">
            <div class="section-title">金额分级规则</div>
            ${renderTier(r)}
        </div>

        <div class="section">
            <div class="section-title">退款进度与幂等演示</div>
            <div class="grid-2">
                <div class="action-panel">
                    <div class="ap-title">退款执行</div>
                    <div class="ap-desc">幂等键 = 退货单号 + 金额。重复点「退款」只会有一笔流水；失败可重试。</div>
                    <div style="margin-bottom:10px">${renderRefundProgress(r)}</div>
                    <div class="ap-actions">
                        <button class="btn blue" id="btnRefund" ${r.state === 'APPROVED' || r.state === 'REFUNDED' ? '' : 'disabled'}>退款（可重复点）</button>
                        <button class="btn amber" id="btnRefundFail" ${r.state === 'APPROVED' ? '' : 'disabled'}>模拟退款失败</button>
                    </div>
                </div>
                <div class="info-box">
                    <div class="k">退款信息</div>
                    <div class="kv-row"><span>退款金额</span><b>${money(r.amountYuan)}</b></div>
                    <div class="kv-row"><span>退款流水</span><b>${esc(r.refundNo || '未退款')}</b></div>
                    <div class="kv-row"><span>尝试次数</span><b>${r.refundAttempts}</b></div>
                    <div class="kv-row"><span>最近错误</span><b style="color:${r.lastRefundError ? '#dc2626' : '#64748b'}">${esc(r.lastRefundError || '无')}</b></div>
                </div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">幂等键</div>
            <div class="chips">${(d.idempotencyKeys || []).length
                ? d.idempotencyKeys.map(k => `<span class="chip ${k.includes('DONE') ? 'ok' : 'warn'}">${esc(k)}</span>`).join('')
                : '<span class="chip">尚未调用退款通道</span>'}</div>
        </div>

        <div class="grid-2" style="margin-top:22px">
            <div>
                <div class="section-title">审批历史（${(d.journal || []).length} 条）</div>
                ${renderJournal(d.journal)}
            </div>
            <div>
                <div class="section-title">检查点（${(d.checkpoints || []).length} 条）</div>
                ${renderCheckpoints(d.checkpoints)}
            </div>
        </div>
    `;

    bindActions(r);
}

function renderJournal(rows) {
    if (!rows || !rows.length) return '<div class="empty">还没有审批决策</div>';
    return `<div class="timeline">` + rows.slice().reverse().map(x => `
        <div class="tl-item ${x.decision === 'REJECTED' ? 'bad' : 'hi'}">
            <div class="tl-top">
                <span class="tl-step">L${x.level} ${esc(x.role)} · ${esc(x.decision === 'APPROVED' ? '通过' : '驳回')}</span>
                <span class="tl-time">${esc(x.operator)} · ${clock(x.at)}</span>
            </div>
            <div class="tl-detail">${esc(x.comment || '')}</div>
        </div>`).join('') + `</div>`;
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    return `<div class="timeline">` + cps.slice().reverse().map((c, i) => `
        <div class="tl-item ${i === 0 ? 'hi' : ''} ${c.step === 'refund-fail' ? 'bad' : ''}">
            <div class="tl-top">
                <span class="tl-step">#${c.seq} ${esc(c.step)}</span>
                ${badge(c.state, 'gray')}
                <span class="tl-time">${clock(c.createdAt)}</span>
            </div>
        </div>`).join('') + `</div>`;
}

/* ------------------------------ 动作 ------------------------------ */

function bindActions(r) {
    const id = encodeURIComponent(r.returnNo);
    const wrap = (fn, okMsg) => async () => {
        try { const res = await fn(); await reload(true, r.returnNo); toast(typeof okMsg === 'function' ? okMsg(res) : okMsg); }
        catch (e) { toast(e.message, true); }
    };
    const btn = (elId, fn) => { const el = document.getElementById(elId); if (el) el.addEventListener('click', fn); };

    btn('btnReview', wrap(() => api(`/api/refunds/${id}/review`, { method: 'POST' }),
        '已进入审批链，等待 L1 审批'));
    btn('btnApprove', wrap(() => api(`/api/refunds/${id}/approve`, {
        method: 'POST', body: JSON.stringify({ operator: ROLES[r.currentLevel], comment: '核实无误，同意退款' })
    }), res => res.approvedAll ? '全部审批通过，可执行退款' : `L${res.refund.currentLevel - 1} 已通过，转到 L${res.refund.currentLevel}`));
    btn('btnReject', async () => {
        try {
            await api(`/api/refunds/${id}/reject`, {
                method: 'POST', body: JSON.stringify({ operator: ROLES[r.currentLevel] || '客服主管', comment: '不符合退货条件' })
            });
            await reload(true, r.returnNo);
            toast('已驳回，退款通道关闭');
        } catch (e) { toast(e.message, true); }
    });
    btn('btnRefund', wrap(() => api(`/api/refunds/${id}/refund`, { method: 'POST' }),
        res => res.duplicated ? `幂等命中：仍是流水 ${res.refund.refundNo}，没有第二笔` : res.message));
    btn('btnRefundFail', wrap(() => api(`/api/refunds/${id}/refund?fail=true`, { method: 'POST' }),
        res => res.message));
    btn('btnCrash', wrap(() => api(`/api/refunds/${id}/crash`, { method: 'POST' }),
        res => `已模拟强杀：审批记录与检查点保留 ${res.checkpointCount} 条`));
    btn('btnResume', wrap(() => api(`/api/refunds/${id}/resume`, { method: 'POST' }),
        res => `已恢复：状态 ${res.refund.state}，已批 ${res.refund.approvals.length} 级`));
}

/* ------------------------------ 顶栏 ------------------------------ */

document.getElementById('btnSeed').addEventListener('click', async () => {
    const b = document.getElementById('btnSeed');
    b.disabled = true; b.textContent = '生成中…';
    try {
        await api('/api/seed', { method: 'POST' });
        await reload(false);
        toast('已生成 4 张退货单：待审 / 三级进行中 / 已退款 / 退款失败');
    } catch (e) { toast(e.message, true); }
    finally { b.disabled = false; b.textContent = '一键造演示单'; }
});

document.getElementById('btnEscalate').addEventListener('click', async () => {
    try {
        const res = await api('/api/escalate', { method: 'POST' });
        await reload();
        toast(res.count ? `已升级 ${res.count} 单（只加一级，不放行）` : '没有需要升级的审批');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        await reload(false);
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnNew').addEventListener('click', async () => {
    try {
        const res = await api('/api/refunds', {
            method: 'POST',
            body: JSON.stringify({ orderNo: 'SO202612080099', customer: '新客户', skuName: '桌面收纳盒', qty: 1, amountYuan: 259, reason: '七天无理由' })
        });
        await reload(true, res.refund.returnNo);
        toast('已创建退货单 ' + res.refund.returnNo + '，需 ' + res.refund.requiredLevels + ' 级审批');
    } catch (e) { toast(e.message, true); }
});

/* ------------------------------ 启动 ------------------------------ */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        await reload(true, hashId || null);
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
