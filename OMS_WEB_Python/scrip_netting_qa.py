"""
UFTFAST OMS - SCRIP NETTING QA (SN-01..SN-11, six extra areas, corner cases)
Source: "Scrip netting: issues for QA" (Dec 22, 2026). Python twin of Scrip_Netting_QA.java.

Offline (default, no browser):  python scrip_netting_qa.py
Live, inside a logged-in session: main.py --mode scrip-netting, or Day Netting menu option 5.

Every scenario is written once and runs against either gateway:
  SimGateway  - in-memory broker. Proves the scripts give PASS on correct behaviour and FAIL on each original bug.
  LiveGateway - the real web platform, through its own order window and by exact order id.

Results: PASS / FAIL / BLOCKED (precondition missing, nothing proven) / REVIEW (a person must judge) /
PENDING (first half done, run again after the market opens).

Live settings (environment variables or prompts):
  SN_SYMBOL, SN_CLIENT                    main client, holding at least 100 matured shares
  SN_FRESH_CLIENTS                        comma list, each with at least 100 and no trades today (one is used up per scenario)
  SN_FOREIGN_CLIENT                       a type F client with at least 100
  SN_COUNTER_BUYER, SN_COUNTER_SELLER     clients that take the other side when a fill is needed
  OMS_USERNAME_2, OMS_PASSWORD_2          second browser login; without it the second browser shares the first session
  SN_MARKET_OPEN, SN_MARKET_CLOSE         Dhaka time, default 10:00 and 14:20
  SN_WAIT_MIN                             minutes SN-10 waits for DSE to have the best bid for fewer than 80 shares, default 10
"""
import csv
import json
import math
import os
import random
import re
import sys
import time
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Callable, Dict, List, Optional, Tuple

import config

Pair = Tuple[float, float]
PASS, FAIL, BLOCKED, REVIEW, PENDING = "PASS", "FAIL", "BLOCKED", "REVIEW", "PENDING"
HIGH, HIGH_ALT, TOUCH, LOW = "HIGH", "HIGH_ALT", "TOUCH", "LOW"
MATURE, BIG = 100, 472  # the document's starting shares, and a bigger holding for the self-test
REPEATS = 20
ORDER_GAP_SEC = 3.2  # the order window allows one order per client and side every 3 seconds
TICK = 0.1
DONE = {"filled", "cancelled", "rejected", "expired"}
PARKED = {"parking", "m-parking", "pending", "offline"}
HERE = os.path.dirname(os.path.abspath(__file__))
STATE_FILE = os.path.join(HERE, "scrip_netting_state.json")
DHAKA = timezone(timedelta(hours=6))


class Blocked(Exception):
    """A precondition is missing, so the scenario proves nothing either way."""


@dataclass
class Order:
    id: str
    side: str
    exchange: str
    qty: float
    filled: float = 0
    status: str = "Accepted"
    exec: str = ""
    price: float = 0
    chain: str = ""
    remarks: str = ""

    @property
    def is_open(self) -> bool:
        return self.status.lower() not in DONE

    @property
    def held(self) -> float:
        """Shares this order takes from saleable: all of it while open, only the filled part once finished."""
        return self.qty if self.is_open else self.filled


@dataclass
class Outcome:
    ok: bool
    order_id: str = ""
    reason: str = ""
    exchange_rejected: bool = False


def expected_saleable(mature: float, bought: Pair, sold: Pair, netting: bool = True) -> Pair:
    """Sells use today's buys on the same exchange first; the rest comes from matured shares, which both exchanges share."""
    if not netting:
        left = mature - sold[0] - sold[1]
        return left, left
    left = mature - max(0, sold[0] - bought[0]) - max(0, sold[1] - bought[1])
    return left + max(0, bought[0] - sold[0]), left + max(0, bought[1] - sold[1])


# =============================================================================
# 1. SIMULATED BROKER (with the original bugs available by id)
# =============================================================================
class SimGateway:
    live = False

    def __init__(self, bugs: Tuple[str, ...] = ()):
        self.bugs, self.book, self.drift, self.flags = set(bugs), {}, {}, {}
        self.mode, self.allowed, self.parking, self.is_open, self.seq = "INDIVIDUAL", None, False, True, 0
        self.mature = MATURE
        self.dse_bid_qty, self.best_ask_qty, self.rejected_modify = 30, 20, set()
        self.late_bid = 0  # how many quote reads show a DSE bid that is too big for SN-10

    def _orders(self, client: str) -> Dict[str, Order]:
        return self.book.setdefault(client, {})

    def _nets(self, client: str) -> bool:
        if client.startswith("F") and "SN-07" not in self.bugs:
            return False
        return self.mode != "NONE" and (self.allowed is None or client in self.allowed)

    def saleable(self, client: str) -> Pair:
        os_ = self._orders(client).values()
        bought = tuple(sum(o.filled for o in os_ if o.side == "BUY" and o.exchange == ex) for ex in ("DSE", "CSE"))
        sold = tuple(sum(o.held for o in os_ if o.side == "SELL" and o.exchange == ex) for ex in ("DSE", "CSE"))
        d = self.drift.get(client, 0)
        a, b = expected_saleable(self.mature, bought, sold, self._nets(client))
        return a + d, b + d

    def orders(self, client: str) -> Dict[str, Order]:
        return dict(self._orders(client))

    def _add(self, client: str, side: str, qty: float, ex: str, status: str = "Accepted", filled: float = 0) -> str:
        self.seq += 1
        oid = f"S{self.seq}"
        self._orders(client)[oid] = Order(oid, side, ex, qty, filled, status)
        foreign = client.startswith("F")
        self.flags[oid] = "Y" if self._nets(client) and not foreign else "N"
        return oid

    def place(self, client: str, side: str, qty: float, ex: str, price: str = HIGH, park: bool = False, force: bool = False) -> Outcome:
        if ex == "Priority":
            return self._priority(client, side, qty)
        if side == "SELL" and qty > self.saleable(client)[ex == "CSE"]:
            return Outcome(False, reason="Saleable quantity exceeded")
        status = "m-parking" if park else "Accepted" if self.is_open else "parking"
        return Outcome(True, self._add(client, side, qty, ex, status))

    def _priority(self, client: str, side: str, qty: float) -> Outcome:
        if side == "SELL" and qty > self.saleable(client)[0]:
            return Outcome(False, reason="Saleable quantity exceeded")
        first = min(qty, self.dse_bid_qty if side == "SELL" else self.best_ask_qty)
        oid = self._add(client, side, first, "DSE", "Filled", first)
        rest = qty - first
        if rest > 0 and not (side == "SELL" and "SN-10" in self.bugs):
            moved = self._add(client, side, rest, "CSE", "Filled", rest)
            if "SN-09" in self.bugs:
                self.flags[moved] = "Y"
        return Outcome(True, oid)

    def bulk_sell(self, client: str, ex: str, qtys: List[int]) -> List[str]:
        return [self.place(client, "SELL", q, ex).order_id for q in qtys]

    def cancel(self, client: str, oid: str) -> Outcome:
        o = self._orders(client)[oid]
        if not o.is_open:
            return Outcome(False, oid, "Order is already closed")
        others = [x for x in self._orders(client).values() if x.id != oid]
        if "SN-01" in self.bugs and any(x.side == "SELL" and x.is_open for x in others):
            self._shift(client, -o.qty)
        if "SN-02" in self.bugs and any(x.side == "BUY" and x.filled and int(x.id[1:]) > int(oid[1:]) for x in others):
            self._shift(client, 50)
        if "SN-03" in self.bugs:
            self._shift(client, -1)
        if "SN-05" in self.bugs and oid in self.rejected_modify:
            self._shift(client, 30)
        o.status = "Cancelled"
        return Outcome(True, oid)

    def _shift(self, client: str, by: float) -> None:
        self.drift[client] = self.drift.get(client, 0) + by

    def modify(self, client: str, oid: str, qty: float, price: str = HIGH, bad: bool = False) -> Outcome:
        o = self._orders(client)[oid]
        if bad:
            self.rejected_modify.add(oid)
            return Outcome(False, oid, "Rejected by exchange", True)
        if not o.is_open or qty < o.filled:
            return Outcome(False, oid, "Quantity is below the filled quantity")
        if qty - o.qty > self.saleable(client)[o.exchange == "CSE"]:
            return Outcome(False, oid, "Saleable quantity exceeded")
        if "SN-04" in self.bugs and qty != o.qty:
            self._shift(client, o.qty - qty)
        o.qty = qty
        return Outcome(True, oid)

    def release(self, client: str, oid: str) -> Outcome:
        self._orders(client)[oid].status = "Accepted"
        return Outcome(True, oid)

    def fill(self, client: str, oid: str, qty: float) -> None:
        o = self._orders(client)[oid]
        o.filled += qty
        o.status = "Filled" if o.filled >= o.qty else "Partially Filled"

    def buy_fill(self, client: str, qty: float, ex: str) -> None:
        self._add(client, "BUY", qty, ex, "Filled", qty)

    def netting(self, client: str, oid: str) -> str:
        return self.flags[oid]

    def no_netting(self, client: str, ex: str) -> Optional[str]:
        """Why a buy by this client on this exchange would not become saleable today; empty when it would, None when RMS cannot be read."""
        return ""

    def offers_bids(self, client: str) -> bool:
        """True when a counterparty can place the bids that a Priority sell by this client needs."""
        return False

    def offer_bids(self, client: str) -> List[Tuple[str, str]]:
        """Adds the missing bids: 30 on DSE and 80 on CSE. Returns client and order id of each."""
        return []

    def race(self, client: str, qty: float, ex: str, oid: str, new_qty: float) -> Tuple[Outcome, Outcome]:
        if "SN-06" in self.bugs or "SN-11" in self.bugs:
            o = self._orders(client)[oid]
            o.qty = new_qty
            return Outcome(True, self._add(client, "SELL", qty, "DSE" if ex == "Priority" else ex)), Outcome(True, oid)
        if self.seq % 2:
            sell = self.place(client, "SELL", qty, ex)
            return sell, self.modify(client, oid, new_qty)
        mod = self.modify(client, oid, new_qty)
        return self.place(client, "SELL", qty, ex), mod

    def quotes(self) -> Dict[str, Dict[str, float]]:
        self.late_bid -= 1
        return {"DSE": {"bid": 100.0, "bidQty": 500 if self.late_bid >= 0 else self.dse_bid_qty, "ask": 100.1, "askQty": self.best_ask_qty},
                "CSE": {"bid": 99.9, "bidQty": 1000, "ask": 100.2, "askQty": 1000}}

    def cash(self, client: str) -> float:
        return 100000.0

    def set_mode(self, mode: str) -> None:
        self.mode = mode

    def allow_only(self, client: str) -> None:
        self.allowed = {client}

    def set_cse_parking(self, on: bool) -> bool:
        old, self.parking = self.parking, on
        return old

    def restore_settings(self) -> None:
        self.mode, self.allowed = "INDIVIDUAL", None

    def market_open(self) -> bool:
        return self.is_open

    def open_market(self) -> None:
        self.is_open = True
        for client, book in self.book.items():
            for o in book.values():
                if o.status == "parking":
                    o.status = "Accepted"
                    if "SN-08" in self.bugs:
                        self.flags[o.id] = "Y"

    def pause(self, seconds: float) -> None:
        pass


# =============================================================================
# 2. LIVE GATEWAY (real order window, exact order ids)
# =============================================================================
BRIDGE_JS = r"""
(function () {
  if (window.__SNQ) return;
  var $ = window.jQuery;
  if (!$) return;
  var Q = window.__SNQ = { log: [] };
  $(document).ajaxComplete(function (e, xhr, o) {
    if (String(o.url).indexOf('orders/') !== -1 && String(o.url).indexOf('live_orders') === -1)
      Q.log.push({ t: Date.now(), url: String(o.url), status: xhr.status, text: String(xhr.responseText || '').slice(0, 600) });
  });
  function visible(el) { return !!el && el.getClientRects().length > 0; }
  function clean(s) { return String(s || '').toUpperCase().split('[')[0].split('.')[0].trim(); }
  function num(v) { var n = parseFloat(String(v === null || v === undefined ? '' : v).split(',').join('')); return isNaN(n) ? null : n; }
  Q.fail = function (done) { return function (x) { done({ error: 'HTTP ' + (x && x.status) }); }; };
  Q.idle = function () { return $.active === 0; };
  Q.openForm = function (side, ex) {
    var wanted = ex === 'CSE' ? 'CSE' : 'DSE';
    if (typeof openOrderWindow === 'function') openOrderWindow(side, wanted);
    else { var b = document.querySelector("[title='Place " + side + " Order'], .new_" + side.toLowerCase() + "_order"); if (!b) return false; b.click(); }
    return true;
  };
  Q.fillIdentity = function (client, symbol, ex) {
    $('#order_type').val('Limit').trigger('change');
    $('#order_client_code').val(client);
    $('#order_instrument').val(symbol).trigger('change');
    var el = document.getElementById({ Priority: 'xcg1', DSE: 'xcg2', CSE: 'xcg3' }[ex]);
    if (!el) return false;
    el.click();
    if ($('#exchange').val() !== ex && typeof switch_exchange === 'function') switch_exchange(el);
    $('#order_client_code').trigger('change');
    return true;
  };
  Q.fillAmount = function (qty, rate, park) {
    $('#order_execuation_type').prop('checked', !!park);
    if ($('#exchange').val() !== 'Priority') $('#limit_order_rate').val(rate).trigger('input');
    $('#order_qty').val(qty).trigger('input');
  };
  Q.form = function () {
    var b = $('.order_submit_btn').filter(function () { return visible(this); })[0];
    return { client: $('#order_client_code').val(), symbol: $('#order_instrument').val(), side: $('#order_side').val(),
      exchange: $('#exchange').val(), qty: num($('#order_qty').val()), rate: num($('#limit_order_rate').val()),
      park: $('#order_execuation_type').prop('checked') === true, saleable: num($('#saleable_qty').val()), disabled: !b || b.disabled };
  };
  Q.submit = function (force) {
    var b = $('.order_submit_btn').filter(function () { return visible(this); })[0];
    if (!b) return false;
    if (force) b.disabled = false;
    if (b.disabled) return false;
    b.click();
    return true;
  };
  Q.openModify = function (id) { modify_order_window(id); };
  Q.modifyForm = function () {
    return { id: String($('#order-modify-form [name=chain_id]').val() || ''), qty: num($('#order_qty_mod').val()), rate: num($('#limit_order_rate_mod').val()) };
  };
  Q.fillModify = function (qty, rate) {
    $('#limit_order_rate_mod').val(rate).trigger('input').trigger('change');
    $('#order_qty_mod').val(qty).trigger('input').trigger('change');
  };
  Q.submitModify = function (force) {
    var b = $('.order_mod_submit_btn').filter(function () { return visible(this); })[0];
    if (!b) return false;
    if (force) b.disabled = false;
    if (b.disabled) return false;
    b.click();
    return true;
  };
  Q.confirmButton = function () {
    return $('#cnfirmConfirmBtn, .jconfirm .jconfirm-buttons .btn-success').filter(function () { return visible(this); })[0] || null;
  };
  Q.confirmAt = function (epochMs) {
    var b = Q.confirmButton();
    if (!b) return false;
    setTimeout(function () { b.click(); }, Math.max(0, epochMs - Date.now()));
    return true;
  };
  Q.closeWindows = function () {
    $('.jconfirm .btn-danger, .modal.show .close, .modal.show [data-dismiss=modal], .winbox .wb-close').filter(function () { return visible(this); }).each(function () { this.click(); });
  };
  Q.details = function (id) { show_hawla_msg(id); };
  Q.nettingText = function () {
    var out = {};
    $('.modal, .jconfirm-box, .winbox, [role=dialog]').filter(function () { return visible(this); }).each(function () {
      var re = /netting[a-z_ ]*[\s:="']*(yes|no|true|false|y|n)\b/gi, m, t = this.innerText || '';
      while ((m = re.exec(t))) out['ytYT'.indexOf(m[1].charAt(0)) !== -1 ? 'Y' : 'N'] = 1;
    });
    return Object.keys(out).sort().join('/');
  };
  Q.flash = function () { var f = document.getElementById('flash-msgs'); return f ? (f.innerText || '').trim() : ''; };
  Q.orders = function (client, symbol, done) {
    var all = [];
    (function page(n) {
      $.get('live_orders/market_orders_compact/', { type: [], order_symbol: symbol, order_client_code: client, limit: 100, page: n }, function (r) {
        var d = (r && r.data) || {};
        (d.items || []).forEach(function (m) {
          if (String(m.client_code).trim().toLowerCase() !== client.toLowerCase() || clean(m.symbol_code) !== clean(symbol)) return;
          all.push({ id: String(m.chain_id), chain: String(m.order_chain_id || m.chain_id), side: m.order_side, exchange: m.exchange,
            status: String(m.order_status), exec: String(m.exec_status || ''), qty: num(m.order_qty) || 0, filled: num(m.cum_qty) || 0,
            price: num(m.order_price) || 0, remarks: String(m.order_remarks || '') });
        });
        if (n < (d.pages || 1) && n < 50) page(n + 1); else done(all);
      }).fail(Q.fail(done));
    })(1);
  };
  Q.saleable = function (client, symbol, done) {
    function portfolio(ex) {
      return $.ajax({ url: 'shared/getsaleable/', data: { clientcode: client, exchange: ex }, dataType: 'json' }).then(function (r) {
        var rows = [].concat.apply([], Array.isArray(r) ? r : ((r && r.data) || [])), v = null; // the platform nests the rows one level
        rows.forEach(function (x) { if (x && clean(x.symbol) === clean(symbol)) v = num('saleable_qty' in x ? x.saleable_qty : x.qty); });
        return v;
      });
    }
    function windowQty(ex) { return $.ajax({ url: 'shared/checksaleable/', data: { clientcode: client, symbol: symbol, exchange: ex }, dataType: 'json' }).then(num); }
    $.when(portfolio('DSE'), portfolio('CSE'), windowQty('DSE'), windowQty('CSE')).then(function (a, b, c, d) {
      done({ dse: a, cse: b, windowDse: c, windowCse: d });
    }, Q.fail(done));
  };
  Q.quotes = function (symbol, done) {
    var p = symbol.split('.');
    $.getJSON('shared/getsymboldata/', { mkt_group: p[1], mkt_symbol: p[0] }, function (d) {
      function side(x) { return { bid: num(d[x + 'bid_price']) || 0, bidQty: num(d[x + 'bid_qty']) || 0, ask: num(d[x + 'ask_price']) || 0, askQty: num(d[x + 'ask_qty']) || 0,
        up: num(d[x + 'circuit_up']) || 0, down: num(d[x + 'circuit_down']) || 0, close: num(d[x + 'close']) || 0, last: num(d[x + 'ltp']) || 0 }; }
      done({ DSE: side(''), CSE: side('cse_') });
    }).fail(Q.fail(done));
  };
  Q.bulk = function (csv, done) {
    var form = new FormData();
    form.append('bulk_order_csv_upload', new File([csv], 'bulk_order.csv', { type: 'text/csv' }));
    $.ajax({ url: '/broker_it/bulk_orders_upload/', type: 'POST', data: form, processData: false, contentType: false })
      .done(function () { done(true); }).fail(function (x) { done({ error: 'HTTP ' + x.status + ' ' + String(x.responseText || '').slice(0, 300) }); });
  };
  // Read only. Why a buy by this client on this exchange would not become saleable today, or an empty reason.
  Q.nets = function (client, symbol, ex, done) {
    var ticker = symbol.split('.')[0];
    $.when($.getJSON('/settings/broker_config_settings', { keyword: 'NETTING' }),
      $.getJSON('/rms/netting_allowed_ticker', { page: 1, limit: 100, ticker: ticker, net_type: 'applicable', exchange: ex }),
      $.getJSON('/rms/netting_blocked_clients', { page: 1, per_page: 100, search_blocked_clients: client })).then(function (a, b, c) {
      var set = {}, data = (a[0] && a[0].data) || {}, tickers = b[0] && b[0].data && b[0].data.items, list = c[0] && c[0].data, out = [];
      Object.keys(data).forEach(function (k) { [].concat(data[k]).forEach(function (s) { if (s && s.key) set[s.key] = String(s.value); }); });
      var mode = set.DAY_NETTING_SETTINGS, on = set['IS_' + ex + '_DAY_NETTING_ENABLED'];
      if (!mode || !on || !tickers || !list || !list.records) return done({ unknown: true });
      if (mode.toUpperCase() === 'NONE') out.push('DAY_NETTING_SETTINGS is NONE');
      if (on.toLowerCase() !== 'true') out.push('IS_' + ex + '_DAY_NETTING_ENABLED is off');
      if (!tickers.some(function (t) { return t.ticker === ticker && t.exchange === ex; })) out.push(ticker + ' is not an applicable ' + ex + ' symbol');
      var listed = list.records.some(function (r) { return String(r.client_code) === client; }), allowed = String(list.is_netting_clients) === 'true';
      if (allowed && !listed) out.push(client + ' is not on the Allowed list');
      if (!allowed && listed) out.push(client + ' is on the Disallowed list');
      done({ reason: out.join(', ') });
    }, function () { done({ unknown: true }); });
  };
  Q.cash = function (client, done) { $.getJSON('shared/getclientdata/', { cln_code: client }, function (d) { done(num(d.b_limit)); }).fail(Q.fail(done)); };
})();
"""


class Browser:
    """One browser window on the trade page."""

    def __init__(self, driver, symbol: str):
        self.driver, self.symbol = driver, symbol
        driver.set_script_timeout(25)

    def _inject(self) -> None:
        self.driver.execute_script(BRIDGE_JS)

    def js(self, body: str, *args):
        self._inject()
        return self.driver.execute_script(body, *args)

    def ask(self, name: str, *args):
        self._inject()
        r = self.driver.execute_async_script(
            f"var a = Array.prototype.slice.call(arguments); __SNQ.{name}.apply(null, a);", *args)
        if isinstance(r, dict) and r.get("error"):
            raise Blocked(f"The platform did not answer '{name}': {r['error']}")
        return r

    def until(self, body: str, seconds: float, *args):
        end = time.time() + seconds
        while True:
            r = self.js(body, *args)
            if r or time.time() > end:
                return r
            time.sleep(0.1)

    def orders(self, client: str) -> Dict[str, Order]:
        return {o["id"]: Order(**o) for o in self.ask("orders", client, self.symbol)}

    def now(self) -> int:
        return int(self.js("return Date.now();"))

    def prepare_order(self, client: str, side: str, qty: float, ex: str, rate: float, park: bool, force: bool) -> str:
        """Fills the order window up to the confirmation box. Returns a refusal text, or '' when ready to confirm."""
        self.js("__SNQ.closeWindows();")
        if not self.js("return __SNQ.openForm(arguments[0], arguments[1]);", side, ex):
            raise Blocked("The order window did not open")
        if not self.until("return $('#order_client_code').is(':visible');", 8):
            raise Blocked("The order window did not open")
        if not self.js("return __SNQ.fillIdentity(arguments[0], arguments[1], arguments[2]);", client, self.symbol, ex):
            raise Blocked(f"Exchange '{ex}' is not offered in the order window")
        time.sleep(0.3)
        self.until("return __SNQ.idle();", 8)
        self.js("__SNQ.fillAmount(arguments[0], arguments[1], arguments[2]);", int(qty), f"{rate:.1f}", park)
        time.sleep(0.2)
        f = self.js("return __SNQ.form();")
        wrong = [k for k, want in (("client", client), ("symbol", self.symbol), ("side", side), ("exchange", ex), ("qty", qty), ("park", park))
                 if f.get(k) != want]
        if ex != "Priority" and abs((f.get("rate") or 0) - rate) > 0.001:
            wrong.append("rate")
        if wrong:
            raise Blocked(f"The order window did not keep these values: {', '.join(wrong)}. Nothing was sent")
        if not self.js("return __SNQ.submit(arguments[0]);", force):
            if side == "SELL" and (f.get("saleable") is not None) and qty > f["saleable"]:
                return f"Order window: quantity is above saleable ({f['saleable']:.0f})"
            raise Blocked("The SELL/BUY button stayed disabled for a reason other than saleable quantity")
        return self._confirm_or_flash()

    def prepare_modify(self, oid: str, qty: float, rate: float) -> str:
        self.js("__SNQ.closeWindows(); __SNQ.openModify(arguments[0]);", oid)
        if not self.until("var m = __SNQ.modifyForm(); return m.id === arguments[0] && m.qty > 0 && __SNQ.idle();", 10, oid):
            raise Blocked(f"The modify window did not load order {oid}")
        self.js("__SNQ.fillModify(arguments[0], arguments[1]);", int(qty), f"{rate:.2f}")
        time.sleep(0.2)
        f = self.js("return __SNQ.modifyForm();")
        if f["qty"] != qty or abs((f["rate"] or 0) - rate) > 0.001:
            raise Blocked("The modify window did not keep the new quantity or price. Nothing was sent")
        if not self.js("return __SNQ.submitModify(false);"):
            return "Modify window: button disabled"
        return self._confirm_or_flash()

    def _confirm_or_flash(self) -> str:
        if self.until("return !!__SNQ.confirmButton();", 5):
            return ""
        text = self.js("return __SNQ.flash();")
        if text:
            return text
        raise Blocked("No confirmation box appeared, so nothing was sent")

    def confirm(self, url_part: str, at_ms: int = 0) -> int:
        """Clicks YES (optionally at an exact clock time). Returns the log position to read the answer from."""
        mark = int(self.js("return __SNQ.log.length;"))
        if not self.js("return __SNQ.confirmAt(arguments[0]);", at_ms):
            raise Blocked(f"No confirmation box for {url_part}")
        return mark

    def answer(self, url_part: str, mark: int, seconds: float = 15) -> Tuple[bool, str]:
        r = self.until("var part = arguments[0]; return __SNQ.log.slice(arguments[1]).filter("
                       "function (x) { return x.url.indexOf(part) !== -1; })[0] || null;", seconds, url_part, mark)
        if not r:
            raise Blocked(f"No answer from {url_part}; the result of this request is unknown")
        text = str(r["text"])
        try:
            data = json.loads(text)
            text = str(data.get("message") or data.get("errors") or text)
        except (ValueError, AttributeError):
            pass
        return 200 <= int(r["status"]) < 300, text


class LiveGateway:
    live = True

    def __init__(self, driver, symbol: str, buyer: str = "", seller: str = "", password: str = "12345"):
        self.symbol = symbol
        self.main, self.second = Browser(driver, symbol), None
        self.buyer, self.seller, self.password = buyer, seller, password
        self.last_order: Dict[Tuple[str, str], float] = {}
        self.app_before: Optional[Dict[str, object]] = None
        self.added_client = ""
        self.fast = False

    # --- reading ---
    def saleable(self, client: str) -> Pair:
        r = self.main.ask("saleable", client, self.symbol)
        if r["dse"] is None or r["cse"] is None:
            raise Blocked(f"The portfolio has no {self.symbol} row for client {client}")
        if r["dse"] != r["windowDse"] or r["cse"] != r["windowCse"]:
            self.mismatch = f"order window shows {r['windowDse']} / {r['windowCse']}"
        else:
            self.mismatch = ""
        return r["dse"], r["cse"]

    mismatch = ""

    def orders(self, client: str) -> Dict[str, Order]:
        return self.main.orders(client)

    def quotes(self) -> Dict[str, Dict[str, float]]:
        return self.main.ask("quotes", self.symbol)

    def cash(self, client: str) -> float:
        return self.main.ask("cash", client) or 0.0

    def netting(self, client: str, oid: str) -> str:
        chain = self.orders(client)[oid].chain
        self.main.js("__SNQ.closeWindows();")
        time.sleep(0.4)
        if self.main.js("return __SNQ.nettingText();"):
            raise Blocked("An older details window would not close")
        self.main.js("__SNQ.details(arguments[0]);", chain)
        flag = self.main.until("return __SNQ.nettingText();", 8) or ""
        self.main.js("__SNQ.closeWindows();")
        if not flag:
            raise Blocked(f"The details of order {oid} show no 'Netting: Y/N' text")
        return flag

    # --- prices ---
    def rate(self, side: str, ex: str, price: str) -> float:
        q = self.quotes()["DSE" if ex == "Priority" else ex]
        # Besides the circuit limits, prices more than about 10% from the last trade are rejected
        top = min(q["up"], math.floor(q["last"] * 11 + 1e-6) / 10 - TICK) if q["last"] else q["up"]
        bottom = max(q["down"], math.ceil(q["last"] * 9 - 1e-6) / 10 + TICK) if q["last"] else q["down"]
        idle = q["last"] or q["close"]
        if price in (HIGH, HIGH_ALT):
            r = top - (TICK if price == HIGH_ALT else 0)
            if not q["up"] or r <= q["bid"]:
                raise Blocked(f"{ex}: no price above the market is available (limit {top:.1f}, bid {q['bid']})")
            return round(r, 1)
        if price == LOW:
            if not q["down"] or (q["ask"] and bottom >= q["ask"]):
                raise Blocked(f"{ex}: no price below the market is available")
            return round(bottom, 1)
        if side == "SELL":  # TOUCH: alone at the front of the queue, so our counterparty trades with this order
            r = q["ask"] - TICK if q["ask"] else q["bid"] + TICK if q["bid"] else idle
            ok = r > q["bid"]
        else:
            r = q["bid"] + TICK if q["bid"] else q["ask"] - TICK if q["ask"] else idle
            ok = not q["ask"] or r < q["ask"]
        if not r or round(r, 1) <= 0 or not ok:
            raise Blocked(f"{ex}: bid and ask are one tick apart, so a private fill cannot be arranged. Try another symbol")
        return round(r, 1)

    # --- orders ---
    def _wait_turn(self, client: str, side: str) -> None:
        left = self.last_order.get((client, side), 0) + ORDER_GAP_SEC - time.time()
        if left > 0:
            time.sleep(left)

    def _new_order(self, client: str, side: str, qty: float, before: set, seconds: float = 12) -> Outcome:
        end, seen = time.time() + seconds, None
        while time.time() < end:
            fresh = [o for i, o in self.orders(client).items() if i not in before and o.side == side]
            seen = next((o for o in fresh if o.qty == qty), fresh[0] if fresh else None)
            if seen and seen.status.lower() not in ("pending", "offline"):
                break
            time.sleep(0.1)
        if not seen:
            raise Blocked("The order was sent but never appeared in the order terminal")
        if seen.status.lower() == "rejected":
            return Outcome(False, seen.id, seen.remarks or "Rejected", True)
        return Outcome(True, seen.id)

    def place(self, client: str, side: str, qty: float, ex: str, price: str = HIGH, park: bool = False, force: bool = False,
              rate: float = 0) -> Outcome:
        rate = rate or (0 if ex == "Priority" else self.rate(side, ex, price))
        before = set(self.orders(client))
        self._wait_turn(client, side)
        refusal = self.main.prepare_order(client, side, qty, ex, rate, park, force)
        if refusal:
            return Outcome(False, reason=refusal)
        mark = self.main.confirm("orders/neworder")
        self.last_order[(client, side)] = time.time()
        ok, text = self.main.answer("orders/neworder", mark)
        return self._new_order(client, side, qty, before) if ok else Outcome(False, reason=text)

    def bulk_sell(self, client: str, ex: str, qtys: List[int]) -> List[str]:
        """Uploads one bulk order file. Each sell gets its own price, so the ids come back in file order."""
        before = set(self.orders(client))
        code, board = self.symbol.split(".")
        high = self.rate("SELL", ex, HIGH)
        prices = [round(high - i * TICK, 1) for i in range(len(qtys))]
        rows = [f"{client},{code},{board},SELL,{q},{rate:.1f},{ex}" for q, rate in zip(qtys, prices)]
        self._wait_turn(client, "SELL")
        self.main.ask("bulk", "\r\n".join(["client code,symbol,board,order side,qty,price,exchange", *rows, ""]))
        self.last_order[(client, "SELL")] = time.time()
        fresh, end = {}, time.time() + 60  # by price
        while time.time() < end and len(fresh) < len(qtys):
            time.sleep(0.5)
            fresh = {round(o.price, 1): o for i, o in self.orders(client).items()
                     if i not in before and o.side == "SELL" and o.exchange == ex and o.status.lower() != "pending"}
        closed = [f"{o.id} is {o.status} {o.remarks}" for o in fresh.values() if not o.is_open]
        ids = [fresh[rate].id for rate in prices if rate in fresh]
        if len(ids) == len(qtys) and not closed:
            return ids
        for o in fresh.values():
            if o.is_open:
                self.cancel(client, o.id)
        raise Blocked(f"The bulk upload gave {len(ids)} of {len(qtys)} sells within 60 seconds. {'; '.join(closed)}"
                      f" Check client {client} for open orders before the next run")

    def _wait_order(self, client: str, oid: str, test: Callable[[Order], bool], seconds: float = 12) -> Optional[Order]:
        end = time.time() + seconds
        while time.time() < end:
            o = self.orders(client).get(oid)
            if o and test(o):
                return o
            time.sleep(0.15)
        return None

    def _send(self, script: str, url: str, oid: str) -> Tuple[bool, str]:
        """Sends the request behind a YES button. The box itself is not used: when YES is clicked before the box has finished
        opening, the page opens no further cancel or release box until it is reloaded."""
        mark = int(self.main.js("return __SNQ.log.length;"))
        self.main.js(script, oid)
        return self.main.answer(url, mark)

    def cancel(self, client: str, oid: str) -> Outcome:
        ok, text = self._send("processCancelOrder([arguments[0]]);", "orders/cancel_order", oid)
        if ok and not self._wait_order(client, oid, lambda o: not o.is_open):
            return Outcome(False, oid, f"Cancel was accepted but the order is still open ({text})")
        return Outcome(ok, oid, text)

    def release(self, client: str, oid: str) -> Outcome:
        ok, text = self._send("$.post('orders/unpark_order', { device: user_device, order_ids: [arguments[0]] });", "orders/unpark_order", oid)
        if ok and not self._wait_order(client, oid, lambda o: o.status.lower() not in PARKED):
            return Outcome(False, oid, "The order is still parked after release")
        return Outcome(ok, oid, text)

    def _modify_result(self, client: str, before: Order, qty: float, rate: float) -> Outcome:
        oid = before.id
        changed = lambda o: o.qty == qty and abs(o.price - rate) < 0.001
        o = self._wait_order(client, oid, lambda x: changed(x) or (x.exec.lower() == "rejected" and before.exec.lower() != "rejected"))
        if o and changed(o) and o.exec.lower() != "rejected":
            return Outcome(True, oid)
        return Outcome(False, oid, (o.remarks if o else "") or "The modify did not take effect", bool(o))

    def modify(self, client: str, oid: str, qty: float, price: str = HIGH, bad: bool = False) -> Outcome:
        before = self.orders(client)[oid]
        rates = [self.rate("SELL", before.exchange, price)]
        if bad:  # the circuit limit when that is too far from the last trade, then off the tick, then above the circuit limit
            high, up = rates[0], self.quotes()[before.exchange]["up"]
            rates = [up] * (up > high + 1.5 * TICK) + [round(high - TICK / 2, 2), round(high * 1.5, 1)]
        last = Outcome(False, oid, "No modify was sent")
        for rate in rates:
            try:
                refusal = self.main.prepare_modify(oid, qty, rate)
            except Blocked as e:  # the window itself refused the price, so nothing was sent
                if not bad:
                    raise
                refusal = str(e)
            if refusal:
                last = Outcome(False, oid, refusal)
                continue
            ok, text = self.main.answer("orders/modify_order", self.main.confirm("orders/modify_order"))
            last = self._modify_result(client, before, qty, rate) if ok else Outcome(False, oid, text)
            if last.ok or last.exchange_rejected:
                return last
        return last

    def fill(self, client: str, oid: str, qty: float) -> None:
        o = self.orders(client)[oid]
        side = "BUY" if o.side == "SELL" else "SELL"
        other = self.buyer if side == "BUY" else self.seller
        if not other or other == client:
            raise Blocked(f"No counterparty client is set for the {side} side")
        r = self.place(other, side, qty, o.exchange, rate=o.price)
        if not r.ok:
            raise Blocked(f"Counterparty {side} failed: {r.reason}")
        if not self._wait_order(client, oid, lambda x: x.filled >= o.filled + qty):
            if self.orders(other)[r.order_id].is_open:
                self.cancel(other, r.order_id)
            raise Blocked("The counterparty order did not trade with the test order")
        if self.orders(client)[oid].filled != o.filled + qty:
            raise Blocked("Someone else also traded with the test order, so the quantities no longer match the test")

    def buy_fill(self, client: str, qty: float, ex: str) -> None:
        r = self.place(client, "BUY", qty, ex, TOUCH)
        if not r.ok:
            raise Blocked(f"The setup buy was refused: {r.reason}")
        try:
            self.fill(client, r.order_id, qty)
        except Blocked:
            if self.orders(client)[r.order_id].is_open:
                self.cancel(client, r.order_id)
            raise

    def no_netting(self, client: str, ex: str) -> Optional[str]:
        r = self.main.ask("nets", client, self.symbol, ex)
        return None if r.get("unknown") else r["reason"]

    def offers_bids(self, client: str) -> bool:
        return self.buyer not in ("", client)

    def offer_bids(self, client: str) -> List[Tuple[str, str]]:
        placed: List[Tuple[str, str]] = []
        if not self.offers_bids(client):
            return placed
        for ex, qty in (("DSE", 30), ("CSE", 80)):
            q = self.quotes()[ex]
            if q["bid"] and (0 < q["bidQty"] < 80 if ex == "DSE" else q["bidQty"] >= 80):
                continue
            o = self.place(self.buyer, "BUY", qty, ex, TOUCH)
            if o.order_id:
                placed.append((self.buyer, o.order_id))
            if o.ok:
                continue
            for _, oid in placed:
                if self.orders(self.buyer)[oid].is_open:
                    self.cancel(self.buyer, oid)
            raise Blocked(f"Client {self.buyer} could not place the {ex} bid: {o.reason}")
        return placed

    def _second(self) -> Browser:
        if self.second:
            return self.second
        import oms_login
        import oms_trade
        from driver_factory import create_driver
        first, drv = self.main.driver, create_driver(config.IS_HEADLESS)
        user, pwd = os.environ.get("OMS_USERNAME_2", ""), os.environ.get("OMS_PASSWORD_2", "")
        try:
            if user and pwd:
                if not oms_login.login(drv, user, pwd):
                    raise Blocked("The second browser could not log in with OMS_USERNAME_2")
            else:
                drv.get(config.BASE_URL)
                for c in first.get_cookies():
                    drv.add_cookie({k: c[k] for k in ("name", "value", "path", "secure") if k in c})
                drv.get(first.current_url)
            oms_trade.navigate_to_trade_page(drv, force=True)
            b = Browser(drv, self.symbol)
            if not b.until("return typeof modify_order_window === 'function';", 15):
                raise Blocked("The second browser did not reach the trade page. Set OMS_USERNAME_2 and OMS_PASSWORD_2")
        except Exception as e:
            drv.quit()
            raise e if isinstance(e, Blocked) else Blocked(f"The second browser failed: {e}")
        self.second = b
        return b

    def race(self, client: str, qty: float, ex: str, oid: str, new_qty: float) -> Tuple[Outcome, Outcome]:
        """Both requests wait at their confirmation box, then both browsers click YES at the same clock time."""
        other = self._second()
        before = self.orders(client)
        rate = 0 if ex == "Priority" else self.rate("SELL", ex, HIGH)
        mod_rate = self.rate("SELL", before[oid].exchange, HIGH)
        self._wait_turn(client, "SELL")
        for text in (self.main.prepare_order(client, "SELL", qty, ex, rate, False, False), other.prepare_modify(oid, new_qty, mod_rate)):
            if text:
                raise Blocked(f"A request was refused before the race started: {text}")
        at = self.main.now() + 1500
        m1, m2 = self.main.confirm("orders/neworder", at), other.confirm("orders/modify_order", at)
        if self.main.now() >= at:
            raise Blocked("The browsers were too slow to fire at the same moment")
        self.last_order[(client, "SELL")] = time.time() + 1.5
        ok1, t1 = self.main.answer("orders/neworder", m1)
        ok2, t2 = other.answer("orders/modify_order", m2)
        sell = self._new_order(client, "SELL", qty, set(before)) if ok1 else Outcome(False, reason=t1)
        mod = self._modify_result(client, before[oid], new_qty, mod_rate) if ok2 else Outcome(False, oid, t2)
        return sell, mod

    # --- RMS settings (shared by everyone on this server) ---
    READ_APP_JS = """
        var out = {};
        document.querySelectorAll('tr').forEach(function (r) {
            ['DAY_NETTING_SETTINGS', 'ALLOW_Z_AND_SPOT_NETTING', 'IS_DSE_DAY_NETTING_ENABLED', 'IS_CSE_DAY_NETTING_ENABLED', 'IS_CSE_PARKING'].forEach(function (k) {
                if ((r.innerText || '').indexOf(k) === -1) return;
                var s = r.querySelector('select'), c = r.querySelector('input[type=checkbox]');
                if (s && s.selectedIndex >= 0) out[k] = s.options[s.selectedIndex].text.trim(); else if (c) out[k] = c.checked;
            });
        });
        return out;"""

    def _read_app(self) -> Dict[str, object]:
        import rms
        rms.navigate_to_application_settings(self.main.driver)
        app = self.main.driver.execute_script(self.READ_APP_JS)
        missing = [k for k in ("DAY_NETTING_SETTINGS", "ALLOW_Z_AND_SPOT_NETTING", "IS_DSE_DAY_NETTING_ENABLED", "IS_CSE_DAY_NETTING_ENABLED") if k not in app]
        if missing:
            raise Blocked(f"RMS settings could not be read ({', '.join(missing)}), so they were not changed")
        return app

    def _write_mode(self, mode_text: str, app: Dict[str, object]) -> None:
        import rms
        rms.configure_all_application_settings(
            self.main.driver, rms.NettingMode.from_str(mode_text), bool(app["IS_DSE_DAY_NETTING_ENABLED"]),
            bool(app["IS_CSE_DAY_NETTING_ENABLED"]), bool(app["ALLOW_Z_AND_SPOT_NETTING"]), self.password)

    def set_mode(self, mode: str) -> None:
        import rms
        app = self._read_app()
        self.app_before = self.app_before or app
        self._write_mode(mode, app)
        now = str(self._read_app()["DAY_NETTING_SETTINGS"]).upper()
        rms.return_to_trade_portal(self.main.driver)
        if not now.startswith(mode):
            raise Blocked(f"DAY_NETTING_SETTINGS is still {now}")

    def allow_only(self, client: str) -> None:
        import rms
        d = self.main.driver
        try:
            if not rms.switch_clients_list(d, True):
                raise Blocked("Clients Day Netting List could not be set to Allowed")
            if not rms.is_client_present_in_list(d, client, True):
                rms.add_client_to_risk_list(d, client, True, self.password)
                self.added_client = client
                if not rms.is_client_present_in_list(d, client, True):
                    raise Blocked(f"Client {client} could not be added to the Allowed list")
        finally:
            rms.return_to_trade_portal(d)

    def set_cse_parking(self, on: bool) -> bool:
        import rms
        d, app = self.main.driver, self._read_app()
        try:
            if "IS_CSE_PARKING" not in app:
                raise Blocked("IS_CSE_PARKING is not on the RMS application settings page")
            old = bool(app["IS_CSE_PARKING"])
            if old != on:
                d.execute_script("""
                    var row = Array.from(document.querySelectorAll('tr')).find(function (r) { return (r.innerText || '').indexOf('IS_CSE_PARKING') !== -1; });
                    row.querySelector('input[type=checkbox]').click();
                    Array.from(document.querySelectorAll('button, a.btn')).find(function (b) { return (b.innerText || '').trim().toLowerCase().indexOf('save changes') !== -1; }).click();""")
                rms.submit_password_authentication(d, self.password)
                time.sleep(1.2)
                if self._read_app().get("IS_CSE_PARKING") != on:
                    raise Blocked("IS_CSE_PARKING did not change")
            return old
        finally:
            rms.return_to_trade_portal(d)

    def restore_settings(self) -> None:
        import rms
        d = self.main.driver
        if self.added_client:
            rms.remove_client_from_risk_list(d, self.added_client, True, self.password)
            if rms.is_client_present_in_list(d, self.added_client, True):
                raise RuntimeError(f"client {self.added_client} is still on the Allowed list")
            self.added_client = ""
        if self.app_before:
            want = str(self.app_before["DAY_NETTING_SETTINGS"])
            self._write_mode(want, self.app_before)
            now = self._read_app()
            if any(now.get(k) != v for k, v in self.app_before.items()):
                raise RuntimeError(f"RMS settings are now {now}, they were {self.app_before}")
            self.app_before = None
        rms.return_to_trade_portal(d)

    def market_open(self) -> bool:
        now = datetime.now(DHAKA)
        opens, closes = os.environ.get("SN_MARKET_OPEN", "10:00"), os.environ.get("SN_MARKET_CLOSE", "14:20")
        return now.weekday() not in (4, 5) and opens <= now.strftime("%H:%M") < closes

    def pause(self, seconds: float) -> None:
        time.sleep(seconds)

    def close(self) -> None:
        if self.second:
            self.second.driver.quit()
            self.second = None


# =============================================================================
# 3. SCENARIO RUN CONTEXT
# =============================================================================
@dataclass
class Setup:
    main: str
    fresh: List[str] = field(default_factory=list)
    foreign: str = ""
    allow_settings: bool = False
    state: dict = field(default_factory=dict)


@dataclass
class Step:
    name: str
    expected: str
    actual: str
    status: str


def show(p: Pair) -> str:
    return f"{p[0]:g} / {p[1]:g}"


SALEABLE_WORDS = re.compile(r"saleable|sellable|share|holding|quantity|qty|insufficient|exceed|stock|balance", re.I)


UNREAD = "The RMS netting settings could not be read, so they were not checked."


class Run:
    def __init__(self, gw, setup: Setup, sid: str, title: str):
        self.gw, self.setup, self.sid, self.title = gw, setup, sid, title
        self.steps: List[Step] = []
        self.note, self.forced = "", ""
        self.mine: List[Tuple[str, str]] = []
        self.extra: Dict[str, float] = {}  # client, matured shares above the document's 100

    # --- recording ---
    def check(self, name: str, expected: str, actual: str, ok: bool) -> bool:
        self.steps.append(Step(name, expected, actual, PASS if ok else FAIL))
        return ok

    def matured(self, client: str, shares: float) -> None:
        """The document starts from 100 matured shares. A client with more keeps the surplus in every expected number."""
        if client not in self.extra and shares > MATURE:
            self.note = (f"{self.note} Client {client} starts with {shares:g} matured shares, not 100, "
                         f"so expected numbers are {shares - MATURE:g} above the document's.").strip()
        self.extra[client] = shares - MATURE

    def expect(self, name: str, client: str, ex: str, own: float, other: float) -> bool:
        """own/other are the document's numbers, the traded exchange first."""
        extra = self.extra.get(client, 0)
        return self.expect_exact(name, client, ex, own + extra, other + extra)

    def expect_exact(self, name: str, client: str, ex: str, own: float, other: float) -> bool:
        """Portfolio must settle on own/other and stay there for two reads."""
        want = (own, other) if ex == "DSE" else (other, own)
        got, hits = (0, 0), 0
        for _ in range(30 if self.gw.live else 1):
            got = self.gw.saleable(client)
            hits = hits + 1 if got == want and not getattr(self.gw, "mismatch", "") else 0
            if hits >= 2:
                break
            self.gw.pause(0.4)
        extra = getattr(self.gw, "mismatch", "")
        ok = got == want and not extra
        return self.check(name, show(want), show(got) + (f" ({extra})" if extra else ""), ok)

    def refused(self, name: str, o: Outcome) -> None:
        if o.ok:
            self.check(name, "refused", f"accepted as {o.order_id}", False)
            return
        clear = bool(SALEABLE_WORDS.search(o.reason))
        self.steps.append(Step(name, "refused", f"refused: {o.reason}", PASS if clear else REVIEW))

    # --- actions that must work for the test to mean anything ---
    def own(self, client: str, o: Outcome, what: str) -> str:
        if o.order_id:
            self.mine.append((client, o.order_id))
        if not o.ok:
            raise Blocked(f"{what} was refused: {o.reason}")
        return o.order_id

    def sell(self, client: str, qty: float, ex: str, price: str = HIGH, park: bool = False) -> str:
        return self.own(client, self.gw.place(client, "SELL", qty, ex, price, park), f"Sell {qty:g} on {ex}")

    def try_sell(self, name: str, client: str, qty: float, ex: str) -> None:
        """Refused by the order window, and by the server when the disabled button is bypassed."""
        for label, force in (("order window", False), ("server, button bypassed", True)):
            o = self.gw.place(client, "SELL", qty, ex, HIGH, False, force)
            if o.order_id:
                self.mine.append((client, o.order_id))
            self.refused(f"{name} ({label})", o)

    def must(self, o: Outcome, what: str) -> None:
        self.check(what, "accepted", "accepted" if o.ok else f"refused: {o.reason}", o.ok)

    def cancel(self, client: str, oid: str, what: str = "Cancel") -> None:
        self.must(self.gw.cancel(client, oid), what)

    # --- clients ---
    def _idle(self, client: str) -> bool:
        return not any(o.is_open for o in self.gw.orders(client).values())

    def fresh(self, not_this: str = "", main_first: bool = False, sold_ok: bool = False, net_ex: str = "") -> str:
        """A client with equal saleable of at least 100 that has not traded today. The main client is kept for the 200 / 100 tests.
        sold_ok also takes a client that only sold today, for tests that ask for no buy today.
        net_ex is the exchange where a buy by this client must become saleable today."""
        off = []
        pool = [self.setup.main] + self.setup.fresh if main_first else self.setup.fresh + [self.setup.main]
        for c in dict.fromkeys(pool):
            if c == not_this:
                continue
            dse, cse = self.gw.saleable(c)
            if dse == cse >= MATURE and not any(
                    o.is_open or (o.filled and not (sold_ok and o.side == "SELL")) for o in self.gw.orders(c).values()):
                why = self._no_netting(c, net_ex) if net_ex else ""
                if why:
                    off.append(why)
                    continue
                self.matured(c, dse)
                return c
        if off:
            raise Blocked(f"No order was placed: shares bought today on {net_ex} would not become saleable. {'; '.join(dict.fromkeys(off))}. See RMS, Netting")
        raise Blocked("This needs a client with at least 100 shares and no trades today in this symbol. Add one to the other clients")

    def _no_netting(self, client: str, ex: str) -> str:
        """Empty when RMS lets this client net on this exchange."""
        why = self.gw.no_netting(client, ex)
        if why is None and UNREAD not in self.note:
            self.note = f"{self.note} {UNREAD}".strip()
        return why or ""

    def start(self, name: str, client: str, ex: str, own: float, other: float) -> None:
        """The starting position. When it is not reached, the test itself never began."""
        if self.expect(name, client, ex, own, other):
            return
        s = self.steps.pop()
        self.steps.append(Step(s.name, s.expected, s.actual, BLOCKED))
        raise Blocked("Stopped at the start: the setup buy filled, but the shares did not become saleable. "
                      f'No sell of this test was placed, so it says nothing yet about "{self.title}"')

    def _oversold(self, client: str) -> bool:
        """More sold than bought today on one exchange: a new buy would first cover that, so the client is no clean start."""
        orders = self.gw.orders(client).values()
        return any(sum(o.filled if o.side == "BUY" else -o.filled for o in orders if o.exchange == ex) < 0 for ex in ("DSE", "CSE"))

    def bought(self, ex: str) -> str:
        """A client 100 higher on the traded exchange (200 / 100 in the document), buying the missing shares when that is enough."""
        seen = []
        for c in dict.fromkeys([self.setup.main] + self.setup.fresh):
            if not self._idle(c):
                seen.append(f"{c} has open orders")
                continue
            if self._oversold(c):
                seen.append(f"{c} has sold more than it bought today")
                continue
            p = self.gw.saleable(c)
            own, other = p if ex == "DSE" else (p[1], p[0])
            if MATURE <= other <= own <= other + MATURE:
                why = self._no_netting(c, ex)
                if why:
                    seen.append(why)
                    continue
                self.matured(c, other)
                if own < other + MATURE:
                    self.gw.buy_fill(c, other + MATURE - own, ex)
                self.start(f"Start: client {c}", c, ex, 2 * MATURE, MATURE)
                return c
            seen.append(f"{c} is at {show(p)}")
        raise Blocked(f"No client can start 100 higher on {ex} than on the other exchange: {'; '.join(seen)}")

    def foreign(self) -> str:
        c = self.setup.foreign
        if not c:
            raise Blocked("SN_FOREIGN_CLIENT is not set")
        return c

    def needs_settings(self) -> None:
        if not self.setup.allow_settings:
            raise Blocked("Changes RMS settings for everyone on this server. Allow it when starting the run")

    def needs_open(self) -> None:
        if not self.gw.market_open():
            raise Blocked("The market is closed")

    def cleanup(self) -> None:
        left = []
        for client, oid in dict.fromkeys(self.mine):
            try:
                o = self.gw.orders(client).get(oid)
                if o and o.is_open and not self.gw.cancel(client, oid).ok:
                    left.append(oid)
            except Exception as e:
                left.append(f"{oid} ({e})")
        if left:
            self.note = f"{self.note} STILL OPEN, cancel by hand: {', '.join(left)}".strip()

    @property
    def status(self) -> str:
        if any(s.status == FAIL for s in self.steps):
            return FAIL
        if self.forced:
            return self.forced
        return REVIEW if any(s.status == REVIEW for s in self.steps) else PASS if self.steps else BLOCKED


# =============================================================================
# 4. SCENARIOS FROM THE QA DOCUMENT
# =============================================================================
def sn01(r: Run, ex: str = "DSE") -> None:
    c = r.bought(ex)
    ids = r.gw.bulk_sell(c, ex, [100, 100])
    r.mine += [(c, i) for i in ids]
    r.expect("1. Two sells of 100", c, ex, 0, 0)
    r.cancel(c, ids[1], "2. Cancel the second")
    r.expect("2. After the cancel", c, ex, 100, 100)


def sn02(r: Run, ex: str = "DSE") -> None:
    c = r.fresh(main_first=ex == "DSE", net_ex=ex)
    oid = r.sell(c, 80, ex, park=True)
    r.expect("1. Parked sell of 80", c, ex, 20, 20)
    r.gw.buy_fill(c, 50, ex)
    r.must(r.gw.release(c, oid), "3. Release the sell")
    r.expect("3. After the release", c, ex, 70, 70)
    r.cancel(c, oid, "4. Cancel the sell")
    r.expect("4. After the cancel", c, ex, 150, 100)


def sn03(r: Run, ex: str = "DSE") -> None:
    c = r.bought(ex)
    for n in range(1, REPEATS + 1):
        oid = r.sell(c, 150, ex)
        r.cancel(c, oid, f"Round {n}: cancel at once")
        if not r.expect(f"Round {n}: after the cancel", c, ex, 200, 100):
            break


def sn04a(r: Run, ex: str = "DSE") -> None:
    c = r.bought(ex)
    oid = r.sell(c, 80, ex)
    r.expect("1. Sell 80", c, ex, 120, 100)
    r.must(r.gw.modify(c, oid, 150), "2. Modify to 150")
    r.expect("2. After 150", c, ex, 50, 50)
    r.must(r.gw.modify(c, oid, 60), "3. Modify to 60")
    r.expect("3. After 60", c, ex, 140, 100)


def sn04b(r: Run, ex: str = "DSE") -> None:
    c = r.bought(ex)
    oid = r.sell(c, 80, ex, TOUCH)
    r.gw.fill(c, oid, 50)
    r.expect("1. Sell 80, 50 filled", c, ex, 120, 100)
    r.must(r.gw.modify(c, oid, 150), "2. Modify to 150")
    r.expect("2. After 150", c, ex, 50, 50)
    if r.gw.orders(c)[oid].filled != 50:
        raise Blocked("More than 50 shares were filled, so step 3 does not apply")
    r.cancel(c, oid, "3. Cancel the rest")
    r.expect("3. After the cancel", c, ex, 150, 100)


def sn05(r: Run, ex: str = "DSE") -> None:
    c = r.bought(ex)
    oid = r.sell(c, 150, ex)
    o = r.gw.modify(c, oid, 180, bad=True)
    if not o.exchange_rejected:
        raise Blocked(f"The exchange did not reject the modify ({'accepted' if o.ok else o.reason})")
    r.expect("2. After the rejected modify", c, ex, 50, 50)
    r.cancel(c, oid, "3. Cancel")
    r.expect("3. After the cancel", c, ex, 200, 100)


def race_checks(r: Run, c: str, tag: str) -> None:
    low = min(min(r.gw.saleable(c)) for _ in range(5 if r.gw.live else 1))
    r.check(f"{tag}Saleable never below 0", ">= 0", f"{low:g}", low >= 0)


def sn06(r: Run, ex: str = "DSE") -> None:
    c = r.bought(ex)
    oid = r.sell(c, 50, ex)
    r.expect("1. Sell 50", c, ex, 150, 100)
    sell, mod = r.gw.race(c, 150 + r.extra[c], ex, oid, 200 + r.extra[c])  # each fits alone, both together do not
    if sell.order_id:
        r.mine.append((c, sell.order_id))
    race_checks(r, c, "2. ")
    won = f"new sell {'accepted' if sell.ok else 'refused'}, modify {'accepted' if mod.ok else 'refused'}"
    r.check("2. Only one goes through", "one accepted, one refused", won, sell.ok != mod.ok)
    if sell.ok != mod.ok:
        r.check("2. The other shows an error", "error text", (mod if sell.ok else sell).reason or "none", bool((mod if sell.ok else sell).reason))
        r.expect_exact("2. Everything is now on sale", c, ex, 0, 0)


def sn07(r: Run) -> None:
    c = r.foreign()
    dse, cse = r.gw.saleable(c)
    if not dse == cse >= MATURE or not r._idle(c):
        raise Blocked(f"Foreign client {c} must have at least 100 shares, the same on DSE and CSE, and no open orders")
    r.matured(c, dse)
    r.gw.buy_fill(c, 100, "DSE")
    r.expect("1. After buying 100", c, "DSE", 100, 100)
    r.try_sell(f"2. Sell {150 + r.extra[c]:g}", c, 150 + r.extra[c], "DSE")
    o = r.gw.place(c, "SELL", 100, "DSE")
    if o.order_id:
        r.mine.append((c, o.order_id))
    r.must(o, "3. Sell 100")
    if o.ok:
        flag = r.gw.netting(c, o.order_id)
        r.check("3. Order details", "Netting: N", f"Netting: {flag}", flag == "N")


def sn08(r: Run) -> None:
    today = datetime.now(DHAKA).strftime("%Y-%m-%d")
    saved = r.setup.state.get("SN-08")
    if saved and saved["date"] == today:
        if not r.gw.market_open():
            raise Blocked("Orders are parked. Run SN-08 again after the market opens")
        for who, want in (("foreign", "N"), ("normal", "Y")):
            c, oid = saved[who]
            r.mine.append((c, oid))
            flag = r.gw.netting(c, oid)
            r.check(f"2. {who.capitalize()} client {c}", f"Netting: {want}", f"Netting: {flag}", flag == want)
        del r.setup.state["SN-08"]
        return
    if r.gw.market_open():
        raise Blocked("Step 1 must run before the market opens")
    clients, ids = {"foreign": r.foreign(), "normal": r.setup.main}, {}
    for who, c in clients.items():
        ids[who] = [c, r.sell(c, 10, "DSE")]
    r.mine.clear()  # they must stay parked until the market opens
    r.setup.state["SN-08"] = {"date": today, **ids}
    r.forced, r.note = PENDING, "Both sells are parked. Run SN-08 again after the market opens"


def sn09(r: Run) -> None:
    r.needs_open()
    for who, c, want in (("Foreign", r.foreign(), "N"), ("Normal", r.setup.main, "Y")):
        q = r.gw.quotes()
        asks = {ex: q[ex]["ask"] for ex in ("DSE", "CSE")}
        if not all(asks.values()) or asks["DSE"] == asks["CSE"]:
            raise Blocked(f"One exchange must have the better ask (DSE {asks['DSE']}, CSE {asks['CSE']})")
        best = min(asks, key=asks.get)
        qty = q[best]["askQty"] + 10
        if qty > 500:
            raise Blocked(f"The best ask holds {q[best]['askQty']:g} shares; too many to buy for a test")
        before = set(r.gw.orders(c))
        r.own(c, r.gw.place(c, "BUY", qty, "Priority"), f"{who} priority buy of {qty:g}")
        moved = wait_moved(r, c, before, "BUY", best)
        if r.check(f"{who} client {c}: rest moves on", "new order on the other exchange", moved.id if moved else "none", bool(moved)):
            flag = r.gw.netting(c, moved.id)
            r.check(f"{who} client {c}: new order", f"Netting: {want}", f"Netting: {flag}", flag == want)


def wait_moved(r: Run, c: str, before: set, side: str, first_ex: str) -> Optional[Order]:
    for _ in range(60 if r.gw.live else 1):
        new = [o for i, o in r.gw.orders(c).items() if i not in before and o.side == side]
        r.mine += [(c, o.id) for o in new if (c, o.id) not in r.mine]
        moved = next((o for o in new if o.exchange != first_ex), None)
        if moved:
            return moved
        r.gw.pause(0.5)
    return None


def wait_for_dse_bid(r: Run) -> None:
    """SN-10 only works while DSE has the best bid for fewer than 80 shares, so wait for that moment."""
    minutes = float(os.environ.get("SN_WAIT_MIN") or 10)
    for n in range(max(1, int(minutes * 30))):
        r.needs_open()
        q = r.gw.quotes()
        dse, cse = q["DSE"], q["CSE"]
        if dse["bid"] > cse["bid"] > 0 and 0 < dse["bidQty"] < 80:
            return
        now = f"DSE bid {dse['bid']} for {dse['bidQty']:g}, CSE bid {cse['bid']}"
        if r.gw.live and n % 15 == 0:
            print(f"  Waiting for DSE to have the best bid, for fewer than 80 shares. Now: {now}")
        r.gw.pause(2)
    raise Blocked(f"DSE did not have the best bid for fewer than 80 shares within {minutes:g} minutes ({now})")


def sn10(r: Run) -> None:
    r.needs_open()
    q = r.gw.quotes()
    top, low = q["DSE"].get("up", 0), q["CSE"].get("down", 0)
    if 0 < top <= low:
        raise Blocked(f"DSE can never have the best bid in this symbol today: its highest price is {top} and the lowest on CSE is {low}. Use another symbol")
    c = r.fresh(net_ex="CSE")
    if not r.gw.offers_bids(c):
        wait_for_dse_bid(r)
    r.gw.buy_fill(c, 100, "CSE")
    r.start("Start: 100 bought on CSE", c, "DSE", 100, 200)
    r.mine += r.gw.offer_bids(c)
    wait_for_dse_bid(r)
    before = set(r.gw.orders(c))
    r.own(c, r.gw.place(c, "SELL", 80, "Priority"), "Priority sell of 80")
    moved = wait_moved(r, c, before, "SELL", "DSE")
    new = [o for i, o in r.gw.orders(c).items() if i not in before]
    if not moved and sum(o.filled for o in new) >= 80:
        raise Blocked("DSE filled all 80, so there was nothing to move")
    if not r.check("2. Rest moves to CSE", "new CSE sell", moved.id if moved else "none", bool(moved)):
        return
    flag = r.gw.netting(c, moved.id)
    r.check("2. New CSE sell", "Netting: Y", f"Netting: {flag}", flag == "Y")
    for _ in range(60 if r.gw.live else 1):
        new = [o for i, o in r.gw.orders(c).items() if i not in before]
        if sum(o.filled for o in new) >= 80:
            break
        r.gw.pause(1)
    if sum(o.filled for o in new) != 80:
        raise Blocked("The 80 shares did not all fill, so the final numbers do not apply")
    on_dse = sum(o.filled for o in new if o.exchange == "DSE")
    r.expect(f"2. All filled, {on_dse:g} on DSE", c, "DSE", 100 - on_dse, 120)


def sn11(r: Run) -> None:
    r.needs_open()
    done = sell_won = modify_won = 0
    for n in range(1, REPEATS + 1):
        try:
            c = r.fresh(sold_ok=True)
        except Blocked:
            if not done:
                raise
            break
        before = set(r.gw.orders(c))
        r.mine += r.gw.offer_bids(c)
        oid = r.sell(c, 10, "DSE")
        sell, mod = r.gw.race(c, 80, "Priority", oid, 90 + r.extra[c])  # each fits alone, both together do not
        if sell.order_id:
            r.mine.append((c, sell.order_id))
        sell_won += sell.ok
        modify_won += mod.ok
        r.gw.pause(3)
        sells = [o for i, o in r.gw.orders(c).items() if i not in before]
        r.mine += [(c, o.id) for o in sells if o.is_open]
        used = sum(o.held for o in sells)
        r.check(f"Round {n}: open plus filled sells", f"<= {100 + r.extra[c]:g}", f"{used:g}", used <= 100 + r.extra[c])
        race_checks(r, c, f"Round {n}: ")
        for o in sells:
            if o.is_open:
                r.gw.cancel(c, o.id)
        done += 1
        if r.status == FAIL:
            break
    if done < REPEATS and r.status != FAIL:
        r.forced = REVIEW
        r.note = f"{r.note} {done} of {REPEATS} rounds ran. Each round can use up 80 shares, so add clients or use one with more.".strip()
    if sell_won + modify_won < done and r.status != FAIL:
        r.forced = REVIEW  # a round where neither got through proves nothing
    r.note = f"{r.note} In {done} rounds the new sell got through {sell_won} times and the modify {modify_won} times.".strip()


# --- extra areas ---
def ex_next_day(r: Run) -> None:
    today = datetime.now(DHAKA).strftime("%Y-%m-%d")
    earlier = {c: d for c, d in r.setup.state.get("traded", {}).items() if d < today}
    if not earlier:
        raise Blocked("No netting trades from an earlier day are recorded. Run this the morning after a live run")
    for c, d in earlier.items():
        if any(o.filled or o.is_open for o in r.gw.orders(c).values()):
            raise Blocked(f"Client {c} already has orders today")
        p = r.gw.saleable(c)
        r.check(f"Client {c}, traded {d}", "DSE equals CSE", show(p), p[0] == p[1])


def ex_cash(r: Run) -> None:
    c = r.bought("DSE")
    start = r.gw.cash(c)
    r.gw.fill(c, r.sell(c, 50, "DSE", TOUCH), 50)
    r.gw.pause(2)
    sold = r.gw.cash(c)
    r.gw.buy_fill(c, 10, "DSE")
    r.gw.pause(2)
    end = r.gw.cash(c)
    r.steps.append(Step("Buying power", "follows the exchange rules", f"{start:,.2f}, after selling 50 {sold:,.2f}, after buying 10 {end:,.2f}", REVIEW))
    r.note = "The document gives no figures for this rule, so a person must judge the recorded amounts"


def ex_allow_list(r: Run) -> None:
    r.needs_settings()
    listed = r.fresh()
    unlisted = r.fresh(not_this=listed)
    r.gw.allow_only(listed)
    for c in (listed, unlisted):
        r.gw.buy_fill(c, 100, "DSE")
    qty, too_many = 200 + r.extra[listed], 200 + r.extra[unlisted]
    o = r.gw.place(listed, "SELL", qty, "DSE")
    if o.order_id:
        r.mine.append((listed, o.order_id))
    r.must(o, f"Listed client {listed}: sell {qty:g}")
    r.expect(f"Unlisted client {unlisted}: after buying 100", unlisted, "DSE", 100, 100)
    r.try_sell(f"Unlisted client {unlisted}: sell {too_many:g}", unlisted, too_many, "DSE")


def ex_netting_off(r: Run) -> None:
    r.needs_settings()
    c = r.fresh(net_ex="DSE")
    r.gw.set_mode("NONE")
    r.gw.buy_fill(c, 100, "DSE")
    r.expect("After buying 100", c, "DSE", 100, 100)
    r.try_sell(f"Sell {200 + r.extra[c]:g}", c, 200 + r.extra[c], "DSE")


def ex_cse_parking(r: Run) -> None:
    today, c = datetime.now(DHAKA).strftime("%Y-%m-%d"), r.setup.main
    saved = r.setup.state.get("EX-06")
    if saved and saved["date"] == today:
        if not r.gw.market_open():
            raise Blocked("The CSE sell is parked. Run EX-06 again after the market opens")
        c, oid = saved["order"]
        r.mine.append((c, oid))
        o = r.gw.orders(c)[oid]
        r.check("Parked sell goes out at the open", "sent", o.status, o.status.lower() not in PARKED | {"rejected"})
        r.cancel(c, oid)
        r.expect("After the cancel", c, "DSE", *saved["before"])
        r.gw.set_cse_parking(saved["flag"])
        del r.setup.state["EX-06"]
        return
    if r.gw.market_open():
        raise Blocked("The CSE sell must be placed before the market opens")
    r.needs_settings()
    flag = r.gw.set_cse_parking(True)
    try:
        before = r.gw.saleable(c)
        oid = r.sell(c, 80, "CSE")
    except Exception:
        r.gw.set_cse_parking(flag)
        raise
    r.mine.clear()
    r.setup.state["EX-06"] = {"date": today, "order": [c, oid], "before": list(before), "flag": flag}
    r.forced, r.note = PENDING, "The CSE sell is parked and IS_CSE_PARKING is on. Run EX-06 again after the market opens"


# =============================================================================
# 5. CORNER CASES (expected numbers worked out from the document's rules)
# =============================================================================
def cc01(r: Run) -> None:
    c = r.bought("DSE")
    a, b = r.sell(c, 100, "DSE"), r.sell(c, 100, "DSE")
    r.expect("Two sells of 100", c, "DSE", 0, 0)
    r.cancel(c, a, "Cancel the first")
    r.expect("After the first cancel", c, "DSE", 100, 100)
    r.cancel(c, b, "Cancel the second")
    r.expect("After both cancels", c, "DSE", 200, 100)


def cc02(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 150, "DSE")
    r.cancel(c, oid)
    again = r.gw.cancel(c, oid)
    r.check("Cancel the same order again", "no effect", again.reason or "accepted, no effect", True)
    r.expect("Shares come back once only", c, "DSE", 200, 100)


def cc03(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 80, "DSE")
    r.refused(f"Modify 80 to {201 + r.extra[c]:g}", r.gw.modify(c, oid, 201 + r.extra[c]))
    r.expect("Nothing changed", c, "DSE", 120, 100)
    r.cancel(c, oid)
    r.expect("After the cancel", c, "DSE", 200, 100)


def cc04(r: Run) -> None:
    c = r.bought("DSE")
    r.try_sell(f"Sell {201 + r.extra[c]:g}, one too many", c, 201 + r.extra[c], "DSE")
    r.expect("Nothing changed", c, "DSE", 200, 100)


def cc05(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 200 + r.extra[c], "DSE")
    r.expect_exact("Sell everything on DSE", c, "DSE", 0, 0)
    r.try_sell("Sell 1 more on CSE", c, 1, "CSE")
    r.cancel(c, oid)
    r.expect("After the cancel", c, "DSE", 200, 100)


def cc06(r: Run) -> None:
    c = r.bought("DSE")
    a = r.sell(c, 150, "DSE")
    b = r.sell(c, 50, "CSE")
    r.expect("150 on DSE and 50 on CSE", c, "DSE", 0, 0)
    r.cancel(c, a, "Cancel the DSE sell")
    r.expect("The CSE sell still holds 50 matured", c, "DSE", 150, 50)
    r.cancel(c, b, "Cancel the CSE sell")
    r.expect("After both cancels", c, "DSE", 200, 100)


def cc07(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 80, "DSE", park=True)
    r.expect("Parked sell of 80", c, "DSE", 120, 100)
    r.cancel(c, oid, "Cancel without releasing")
    r.expect("After the cancel", c, "DSE", 200, 100)


def cc08(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.own(c, r.gw.place(c, "BUY", 50, "DSE", LOW), "Buy 50 below the market")
    r.expect("An unfilled buy adds nothing", c, "DSE", 200, 100)
    r.cancel(c, oid)
    r.expect("After the cancel", c, "DSE", 200, 100)


def cc09(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 80, "DSE")
    r.must(r.gw.modify(c, oid, 80, HIGH_ALT), "Modify the price only")
    r.expect("Quantity unchanged", c, "DSE", 120, 100)
    r.cancel(c, oid)
    r.expect("After the cancel", c, "DSE", 200, 100)


def cc10(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 80, "DSE", TOUCH)
    r.gw.fill(c, oid, 50)
    o = r.gw.modify(c, oid, 40)
    r.check("Modify below the filled 50", "refused", "accepted" if o.ok else f"refused: {o.reason}", not o.ok)
    r.expect("Nothing changed", c, "DSE", 120, 100)
    r.cancel(c, oid, "Cancel the rest")
    r.expect("After the cancel", c, "DSE", 150, 100)


def cc11(r: Run) -> None:
    c = r.bought("DSE")
    oid = r.sell(c, 80, "DSE")
    for qty, own, other in ((150, 50, 50), (60, 140, 100), (200, 0, 0), (100, 100, 100)):
        r.must(r.gw.modify(c, oid, qty), f"Modify to {qty}")
        r.expect(f"After {qty}", c, "DSE", own, other)
    r.cancel(c, oid)
    r.expect("After the cancel", c, "DSE", 200, 100)


SCENARIOS: List[Tuple[str, str, Callable[[Run], None]]] = [
    # In the document's order: the issues, the extra areas, then the corner cases. A client that has traded cannot be used
    # again for SN-02, SN-10, SN-11, EX-01 SN-02, EX-04 and EX-05 on the same day, so a full run needs several clients.
    ("SN-01", "Two sells close together, then one cancelled", sn01),
    ("SN-02", "A buy filled while a sell was waiting", sn02),
    ("SN-03", "Cancelling a sell right after placing it", sn03),
    ("SN-04 A", "Modifying a sell", sn04a),
    ("SN-04 B", "Modifying a partly filled sell", sn04b),
    ("SN-05", "Cancelling after a rejected modify", sn05),
    ("SN-06", "Two sell requests at the same moment", sn06),
    ("SN-07", "Foreign clients must not net", sn07),
    ("SN-08", "Foreign clients' parked orders", sn08),
    ("SN-09", "Foreign clients' priority buys", sn09),
    ("SN-10", "A priority sell did not move to the other exchange", sn10),
    ("SN-11", "A priority sell ignored the client's other open sells", sn11),
    ("EX-01 SN-01", "Netting on CSE: two sells, one cancelled", lambda r: sn01(r, "CSE")),
    ("EX-01 SN-02", "Netting on CSE: buy filled while a sell was waiting", lambda r: sn02(r, "CSE")),
    ("EX-01 SN-03", "Netting on CSE: cancel right after placing", lambda r: sn03(r, "CSE")),
    ("EX-01 SN-04 A", "Netting on CSE: modifying a sell", lambda r: sn04a(r, "CSE")),
    ("EX-01 SN-04 B", "Netting on CSE: modifying a partly filled sell", lambda r: sn04b(r, "CSE")),
    ("EX-02", "Next day", ex_next_day),
    ("EX-03", "Cash", ex_cash),
    ("EX-04", "Client allow-list", ex_allow_list),
    ("EX-05", "Netting off", ex_netting_off),
    ("EX-06", "CSE parked orders", ex_cse_parking),
    ("CC-01", "Corner: cancel the first of two sells", cc01),
    ("CC-02", "Corner: cancel the same order twice", cc02),
    ("CC-03", "Corner: modify above saleable", cc03),
    ("CC-04", "Corner: sell one share too many", cc04),
    ("CC-05", "Corner: sell everything, then one more on CSE", cc05),
    ("CC-06", "Corner: sells on both exchanges share matured shares", cc06),
    ("CC-07", "Corner: cancel a parked sell without releasing it", cc07),
    ("CC-08", "Corner: an unfilled buy is not saleable", cc08),
    ("CC-09", "Corner: modify the price only", cc09),
    ("CC-10", "Corner: modify below the filled quantity", cc10),
    ("CC-11", "Corner: several modifies in a row", cc11),
]
BEFORE_OPEN = ("SN-08", "EX-06", "EX-02")


def run_one(gw, setup: Setup, sid: str, title: str, fn: Callable[[Run], None]) -> Run:
    r = Run(gw, setup, sid, title)
    try:
        fn(r)
    except Blocked as e:
        r.forced, r.note = BLOCKED, str(e)
    except Exception as e:  # a script or browser error proves nothing about netting
        r.forced, r.note = BLOCKED, f"Script error: {type(e).__name__}: {e}"
    finally:
        r.cleanup()
        if sid in ("EX-04", "EX-05"):
            if sid == "EX-04":
                r.note = f"{r.note} Check by hand that the Clients Day Netting List is back on its earlier choice".strip()
            try:
                gw.restore_settings()
            except Exception as e:
                r.note = f"{r.note} RMS SETTINGS NOT RESTORED, fix by hand: {e}".strip()
                r.forced = r.forced or REVIEW
    return r


def print_run(r: Run) -> None:
    print(f"\n[{r.status}] {r.sid} - {r.title}")
    for s in r.steps:
        print(f"   {s.status:<6} {s.name:<48} expected {s.expected:<32} got {s.actual}")
    if r.note:
        print(f"   Note: {r.note}")


def print_scorecard(runs: List[Run]) -> None:
    print("\n+---------------+---------+------------------------------------------------------------------+")
    print(f"| {'ID':<13} | {'Result':<7} | {'Issue':<64} |")
    print("+---------------+---------+------------------------------------------------------------------+")
    for r in runs:
        print(f"| {r.sid:<13} | {r.status:<7} | {r.title[:64]:<64} |")
    print("+---------------+---------+------------------------------------------------------------------+")
    print(" | ".join(f"{k}: {sum(r.status == k for r in runs)}" for k in (PASS, FAIL, BLOCKED, REVIEW, PENDING)))


# =============================================================================
# 6. OFFLINE SELF-TEST
# =============================================================================
def _simulate(sid: str, bugs: Tuple[str, ...] = (), mature: float = MATURE) -> Run:
    _, title, fn = next(s for s in SCENARIOS if s[0] == sid)
    gw = SimGateway(bugs)
    gw.mature = mature
    setup = Setup("N0", [f"N{i}" for i in range(1, 25)], "F1", True)
    if sid in ("SN-08", "EX-06"):
        gw.is_open = False
        first = run_one(gw, setup, sid, title, fn)
        if first.status != PENDING:
            return first
        gw.open_market()
    if sid == "EX-02":
        setup.state["traded"] = {"N0": "2000-01-01"}
    return run_one(gw, setup, sid, title, fn)


def _random_walk(seed: int, steps: int = 400) -> bool:
    """Any order of actions: never negative, and cancelling every open sell gives back exactly what was not sold."""
    rnd, gw, c = random.Random(seed), SimGateway(), "N0"
    for _ in range(steps):
        open_ = [o for o in gw.orders(c).values() if o.is_open]
        ex, qty = rnd.choice(("DSE", "CSE")), rnd.randint(1, 120)
        action = rnd.choice(("sell", "buy", "cancel", "modify", "fill"))
        before = gw.saleable(c)
        if action == "sell":
            o = gw.place(c, "SELL", qty, ex)
            if o.ok and rnd.random() < 0.3:
                gw.cancel(c, o.order_id)
                if gw.saleable(c) != before:
                    return False
        elif action == "buy" and rnd.random() < 0.3:
            gw.buy_fill(c, qty, ex)
        elif open_ and action != "buy":
            o = rnd.choice(open_)
            if action == "cancel":
                gw.cancel(c, o.id)
            elif action == "modify":
                gw.modify(c, o.id, qty)
            elif o.qty > o.filled:
                gw.fill(c, o.id, rnd.randint(1, int(o.qty - o.filled)))
        if min(gw.saleable(c)) < 0:
            return False
    for o in gw.orders(c).values():
        if o.is_open:
            gw.cancel(c, o.id)
    book = gw.orders(c).values()
    owned = MATURE + sum(o.filled if o.side == "BUY" else -o.filled for o in book)
    dse, cse = gw.saleable(c)
    day = [max(0, sum(o.filled * (1 if o.side == "BUY" else -1) for o in book if o.exchange == ex)) for ex in ("DSE", "CSE")]
    return dse - day[0] == cse - day[1] and dse + day[1] == owned


def test_scrip_netting_qa_offline(verbose: bool = False) -> bool:
    print("\n=== SCRIP NETTING QA: OFFLINE SELF-TEST (simulated broker, not the platform) ===")
    failures = []
    for mature in (MATURE, BIG):
        good = 0
        for sid, _, _ in SCENARIOS:
            r = _simulate(sid, mature=mature)
            ok = r.status == (REVIEW if sid == "EX-03" else PASS)
            if (verbose and mature == MATURE) or not ok:
                print_run(r)
            good += ok
            if not ok:
                failures.append(f"{sid} gave {r.status} on correct behaviour with {mature} matured shares")
        print(f"  Correct broker : {good}/{len(SCENARIOS)} scenarios give the expected result with {mature} matured shares")
    bugs = [("SN-01", "SN-01"), ("SN-02", "SN-02"), ("SN-03", "SN-03"), ("SN-04", "SN-04 A"), ("SN-04", "SN-04 B"), ("SN-05", "SN-05"),
            ("SN-06", "SN-06"), ("SN-07", "SN-07"), ("SN-08", "SN-08"), ("SN-09", "SN-09"), ("SN-10", "SN-10"), ("SN-11", "SN-11"),
            ("SN-01", "EX-01 SN-01"), ("SN-02", "EX-01 SN-02"), ("SN-03", "EX-01 SN-03"), ("SN-04", "EX-01 SN-04 A"), ("SN-04", "EX-01 SN-04 B"),
            ("SN-01", "CC-01"), ("SN-03", "CC-02"), ("SN-04", "CC-11")]
    missed = [f"bug {b} was not caught by {s}" for b, s in bugs
              if any(_simulate(s, (b,), m).status != FAIL for m in (MATURE, BIG))]
    print(f"  Broken broker  : {len(bugs) - len(missed)}/{len(bugs)} injected bugs are caught")
    for late, want in ((3, PASS), (10 ** 6, BLOCKED)):  # SN-10 waits for the DSE bid, and trades nothing when it never comes
        gw = SimGateway()
        gw.late_bid = late
        r = run_one(gw, Setup("N0", ["N1"]), "SN-10", "", sn10)
        if r.status != want or (want == BLOCKED and gw.seq):
            missed.append(f"SN-10 gave {r.status} instead of {want} while waiting for the DSE bid")
    if [s[0] for s in pick("11,10,4,SN-10")] != ["SN-11", "SN-10", "SN-04 A", "SN-04 B"] or serials()[11] != "EX-01" or serials()[17] != "CC-01":
        missed.append("the serial numbers do not pick the right tests")
    walks = [s for s in range(200) if not _random_walk(s)]
    print(f"  Random orders  : {200 - len(walks)}/200 random sequences keep the rules")
    failures += missed + [f"random sequence {s} broke a rule" for s in walks]
    for f in failures:
        print(f"  [FAIL] {f}")
    print(f"[SCRIP NETTING QA OFFLINE] {'ALL PASSED' if not failures else 'FAILED'}")
    return not failures


# =============================================================================
# 7. LIVE CONSOLE
# =============================================================================
def _load_state() -> dict:
    try:
        with open(STATE_FILE, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def _save_state(state: dict) -> None:
    with open(STATE_FILE, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2)


def _save_csv(runs: List[Run]) -> str:
    path = os.path.join(HERE, f"scrip_netting_results_{datetime.now():%Y%m%d_%H%M%S}.csv")
    with open(path, "w", newline="", encoding="utf-8-sig") as f:
        w = csv.writer(f)
        w.writerow(["ID", "Issue", "Result", "Step", "Expected", "Actual", "Step result", "Note"])
        for r in runs:
            for s in r.steps or [Step("", "", "", "")]:
                w.writerow([r.sid, r.title, r.status, s.name, s.expected, s.actual, s.status, r.note])
    return path


def serials() -> List[str]:
    """Serial 1 is SN-01, 10 is SN-10, 11 is SN-11, then EX-01 (12) to EX-06 and CC-01 (18) to CC-11."""
    return list(dict.fromkeys(s[0][:5] for s in SCENARIOS))


def print_serials() -> None:
    print("\n  Serial  ID      Test")
    for n, sid in enumerate(serials(), 1):
        print(f"  {n:>4}    {sid}   {' / '.join(s[1] for s in SCENARIOS if s[0][:5] == sid)}")


def pick(choice: str) -> List[Tuple[str, str, Callable[[Run], None]]]:
    """'ALL', or a comma list of serial numbers or ids, run in the order typed. SN-04 picks both A and B; EX-01 all CSE repeats."""
    wanted = [w.strip().upper() for w in choice.split(",") if w.strip()]
    if not wanted or "ALL" in wanted:
        return SCENARIOS
    numbers, out = serials(), []
    for w in wanted:
        sid = numbers[int(w) - 1] if w.isdecimal() and 0 < int(w) <= len(numbers) else w
        found = [s for s in SCENARIOS if s[0] == sid or s[0].startswith(sid + " ")]
        if not found:
            print(f"[SCRIP NETTING QA] '{w}' is not a serial number or id on the list.")
            return []
        out += [s for s in found if s not in out]
    return out


def run_live(driver, scenarios, setup: Setup, gw: LiveGateway) -> List[Run]:
    runs, traded = [], {}
    try:
        for sid, title, fn in scenarios:
            print(f"\n>>> Running {sid} - {title}")
            r = run_one(gw, setup, sid, title, fn)
            print_run(r)
            runs.append(r)
            _save_state(setup.state)
        today = datetime.now(DHAKA).strftime("%Y-%m-%d")
        for c in [setup.main] + setup.fresh:
            try:
                if any(o.filled for o in gw.orders(c).values()):
                    traded[c] = today
            except Exception:
                pass
        setup.state["traded"] = {**setup.state.get("traded", {}), **traded}
    finally:
        _save_state(setup.state)
        gw.close()
    print_scorecard(runs)
    print(f"[RESULTS] {_save_csv(runs)}")
    return runs


def run_console(driver) -> None:
    ask = config.read_line_with_timeout
    print("\n=== 5. SCRIP NETTING QA (SN-01..SN-11, EXTRA AREAS, CORNER CASES) ===")
    print("  1. Offline self-test, no orders [ENTER=Default]")
    print("  2. Live: run everything in serial order, SN-01 first")
    print("  3. Live: choose from the serial list, for example 10,11")
    print("  4. Live: before-open and next-day checks (SN-08, EX-06, EX-02)")
    print("  5. Live: Priority sell tests, SN-10 then SN-11")
    print("  0. Back")
    ch = ask("Enter Choice (0-5, ENTER=1): ", "1")
    if ch == "0":
        return
    if ch not in ("2", "3", "4", "5") or driver is None:
        test_scrip_netting_qa_offline(verbose=True)
        return
    if ch == "3":
        print_serials()
    ids = {"2": "ALL", "4": ",".join(BEFORE_OPEN), "5": "SN-10,SN-11"}.get(ch) or ask("Serial numbers, in the order to run them (comma separated): ", "")
    chosen = pick(ids) if ids else []
    if not chosen:
        print("[SCRIP NETTING QA] No scenario matches that choice.")
        return
    env = os.environ.get
    # The Priority tests need a symbol that can trade higher on DSE than on CSE; IDLC cannot
    d = dict(zip(("SN_SYMBOL", "SN_CLIENT", "SN_FRESH_CLIENTS", "SN_COUNTER_BUYER", "SN_COUNTER_SELLER"),
                 ("CITYBANK", "01007", "37315,24922", "34601", "00508") if all(s[0] in ("SN-10", "SN-11") for s in chosen) else ("IDLC", "34649", "", "00600", "00600")))
    symbol = ask(f"Symbol (ENTER={env('SN_SYMBOL', d['SN_SYMBOL'])}): ", env("SN_SYMBOL", d["SN_SYMBOL"])).upper()
    symbol = symbol if "." in symbol else f"{symbol}.PUBLIC"
    main = ask(f"Main client, holding at least 100 shares (ENTER={env('SN_CLIENT', d['SN_CLIENT'])}): ", env("SN_CLIENT", d["SN_CLIENT"]))
    if not main:
        print("[SCRIP NETTING QA] A main client is required.")
        return
    fresh = [x.strip() for x in ask(f"Other clients with at least 100 shares and no trades today, comma separated (ENTER={env('SN_FRESH_CLIENTS', d['SN_FRESH_CLIENTS']) or 'none'}): ",
                                         env("SN_FRESH_CLIENTS", d["SN_FRESH_CLIENTS"])).split(",") if x.strip()]
    foreign = ask("Foreign (type F) client with at least 100 shares: ", env("SN_FOREIGN_CLIENT", ""))
    buyer = ask(f"Counterparty that buys (ENTER={env('SN_COUNTER_BUYER', d['SN_COUNTER_BUYER'])}): ", env("SN_COUNTER_BUYER", d["SN_COUNTER_BUYER"]))
    seller = ask(f"Counterparty that sells (ENTER={env('SN_COUNTER_SELLER', d['SN_COUNTER_SELLER'])}): ", env("SN_COUNTER_SELLER", d["SN_COUNTER_SELLER"]))
    settings = ask("Allow RMS setting changes? They affect everyone on this server (1=YES, ENTER=NO): ", "0") == "1"
    pwd = ask("RMS password (ENTER=12345): ", "12345") if settings else "12345"
    print(f"\n  Run order: {', '.join(s[0] for s in chosen)}")
    print(f"[CONFIRM] {len(chosen)} scenario(s) will place, modify and cancel REAL orders on {config.BASE_URL}")
    print(f"          Symbol {symbol} | clients {', '.join([main] + fresh)} | foreign {foreign or '-'} | counterparties {buyer or '-'} / {seller or '-'}")
    if ask("Type YES to start: ", "") != "YES":
        print("[SCRIP NETTING QA] Not started. No orders were placed.")
        return
    import oms_trade
    if not oms_trade.is_already_on_trade_page(driver):
        oms_trade.navigate_to_trade_page(driver, force=True)
    ready = "return typeof modify_order_window === 'function' && typeof processCancelOrder === 'function';"
    if not driver.execute_script(ready):  # the home address can still show the dashboard
        oms_trade.navigate_to_trade_page(driver, force=True)
        time.sleep(3)
    if not driver.execute_script(ready):
        print("[SCRIP NETTING QA] The trade page did not open. No orders were placed.")
        return
    run_live(driver, chosen, Setup(main, fresh, foreign, settings, _load_state()), LiveGateway(driver, symbol, buyer, seller, pwd))


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.exit(0 if test_scrip_netting_qa_offline(verbose="-v" in sys.argv) else 1)
