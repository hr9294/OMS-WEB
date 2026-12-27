import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Scanner;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.openqa.selenium.By;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.support.ui.WebDriverWait;

/**
 * UFTFAST OMS - SCRIP NETTING QA (SN-01..SN-11, six extra areas, corner cases)
 * Source: "Scrip netting: issues for QA" (Dec 22, 2026). Java twin of scrip_netting_qa.py.
 *
 * Offline (no browser): run this class with argument "test", or choose option 1.
 * Live, inside a logged-in session: Day Netting menu option 5, or run this class and choose option 2.
 *
 * Every scenario is written once and runs against either gateway:
 *   SimGateway  - in-memory broker. Proves the scripts give PASS on correct behaviour and FAIL on each original bug.
 *   LiveGateway - the real web platform, through its own order window and by exact order id.
 *
 * Results: PASS / FAIL / BLOCKED (precondition missing, nothing proven) / REVIEW (a person must judge) /
 * PENDING (first half done, run again after the market opens).
 *
 * Live settings (environment variables or prompts):
 *   SN_SYMBOL, SN_CLIENT                  main client, holding at least 100 matured shares
 *   SN_FRESH_CLIENTS                      comma list, each with at least 100 and no trades today (one is used up per scenario)
 *   SN_FOREIGN_CLIENT                     a type F client with at least 100
 *   SN_COUNTER_BUYER, SN_COUNTER_SELLER   clients that take the other side when a fill is needed
 *   OMS_USERNAME_2, OMS_PASSWORD_2        second browser login; without it the second browser shares the first session
 *   SN_MARKET_OPEN, SN_MARKET_CLOSE       Dhaka time, default 10:00 and 14:20
 *   SN_WAIT_MIN                           minutes SN-10 waits for DSE to have the best bid for fewer than 80 shares, default 10
 */
public class Scrip_Netting_QA {
    static final String PASS = "PASS", FAIL = "FAIL", BLOCKED = "BLOCKED", REVIEW = "REVIEW", PENDING = "PENDING";
    static final int MATURE = 100, BIG = 472; // the document's starting shares, and a bigger holding for the self-test
    static int repeats = 20;
    static final long ORDER_GAP_MS = 3200; // the order window allows one order per client and side every 3 seconds
    static final double TICK = 0.1;
    static final Set<String> DONE = Set.of("filled", "cancelled", "rejected", "expired");
    static final Set<String> PARKED = Set.of("parking", "m-parking", "pending", "offline");
    static final Path STATE_FILE = Paths.get("scrip_netting_state.properties");
    static final ZoneId DHAKA = ZoneId.of("Asia/Dhaka");

    enum Price { HIGH, HIGH_ALT, TOUCH, LOW }

    /** A precondition is missing, so the scenario proves nothing either way. */
    static class Blocked extends RuntimeException {
        private static final long serialVersionUID = 1L;
        Blocked(String message) { super(message); }
    }

    static class Order {
        String id, side, exchange, status, exec = "", chain = "", remarks = "";
        double qty, filled, price;

        Order(String id, String side, String exchange, double qty, double filled, String status) {
            this.id = id; this.side = side; this.exchange = exchange; this.qty = qty; this.filled = filled; this.status = status;
        }

        boolean isOpen() { return !DONE.contains(status.toLowerCase(Locale.ROOT)); }

        /** Shares this order takes from saleable: all of it while open, only the filled part once finished. */
        double held() { return isOpen() ? qty : filled; }
    }

    static class Outcome {
        final boolean ok, exchangeRejected;
        final String orderId, reason;

        Outcome(boolean ok, String orderId, String reason, boolean exchangeRejected) {
            this.ok = ok; this.orderId = orderId; this.reason = reason; this.exchangeRejected = exchangeRejected;
        }

        static Outcome ok(String id) { return new Outcome(true, id, "", false); }
        static Outcome no(String id, String reason) { return new Outcome(false, id, reason, false); }
    }

    static class Quote { double bid, bidQty, ask, askQty, up, down, close, last; }

    interface Gateway {
        boolean live();
        double[] saleable(String client);
        Map<String, Order> orders(String client);
        Outcome place(String client, String side, double qty, String ex, Price price, boolean park, boolean force);
        List<String> bulkSell(String client, String ex, int... qtys);
        Outcome cancel(String client, String id);
        Outcome modify(String client, String id, double qty, Price price, boolean bad);
        Outcome release(String client, String id);
        void fill(String client, String id, double qty);
        void buyFill(String client, double qty, String ex);
        String netting(String client, String id);
        /** Why a buy by this client on this exchange would not become saleable today; empty when it would, null when RMS cannot be read. */
        default String noNetting(String client, String ex) { return ""; }
        /** True when a counterparty can place the bids that a Priority sell by this client needs. */
        default boolean offersBids(String client) { return false; }
        /** Adds the missing bids: 30 on DSE and 80 on CSE. Returns client and order id of each. */
        default List<List<String>> offerBids(String client) { return List.of(); }
        Outcome[] race(String client, double qty, String ex, String id, double newQty);
        Map<String, Quote> quotes();
        double cash(String client);
        void setMode(String mode);
        void allowOnly(String client);
        boolean setCseParking(boolean on);
        void restoreSettings();
        boolean marketOpen();
        void pause(double seconds);
        default String mismatch() { return ""; }
        default Outcome modify(String client, String id, double qty) { return modify(client, id, qty, Price.HIGH, false); }
    }

    /** Sells use today's buys on the same exchange first; the rest comes from matured shares, which both exchanges share. */
    static double[] expectedSaleable(double mature, double[] bought, double[] sold, boolean netting) {
        if (!netting) {
            double left = mature - sold[0] - sold[1];
            return new double[] {left, left};
        }
        double left = mature - Math.max(0, sold[0] - bought[0]) - Math.max(0, sold[1] - bought[1]);
        return new double[] {left + Math.max(0, bought[0] - sold[0]), left + Math.max(0, bought[1] - sold[1])};
    }

    // =========================================================================
    // 1. SIMULATED BROKER (with the original bugs available by id)
    // =========================================================================
    static class SimGateway implements Gateway {
        final Set<String> bugs;
        final Map<String, Map<String, Order>> book = new LinkedHashMap<>();
        final Map<String, Double> drift = new HashMap<>();
        final Map<String, String> flags = new HashMap<>();
        final Set<String> rejectedModify = new HashSet<>();
        String mode = "INDIVIDUAL", allowed;
        boolean parking, isOpen = true;
        int seq;
        double mature = MATURE;
        final double dseBidQty = 30, bestAskQty = 20;
        int lateBid; // how many quote reads show a DSE bid that is too big for SN-10

        SimGateway(String... bugs) { this.bugs = new HashSet<>(Arrays.asList(bugs)); }

        private Map<String, Order> own(String client) { return book.computeIfAbsent(client, k -> new LinkedHashMap<>()); }

        private boolean nets(String client) {
            if (client.startsWith("F") && !bugs.contains("SN-07")) return false;
            return !"NONE".equals(mode) && (allowed == null || allowed.equals(client));
        }

        private double sum(String client, String side, String ex) {
            return own(client).values().stream().filter(o -> o.side.equals(side) && o.exchange.equals(ex))
                    .mapToDouble(o -> "BUY".equals(side) ? o.filled : o.held()).sum();
        }

        @Override public boolean live() { return false; }

        @Override public double[] saleable(String client) {
            double[] s = expectedSaleable(mature, new double[] {sum(client, "BUY", "DSE"), sum(client, "BUY", "CSE")},
                    new double[] {sum(client, "SELL", "DSE"), sum(client, "SELL", "CSE")}, nets(client));
            double d = drift.getOrDefault(client, 0.0);
            return new double[] {s[0] + d, s[1] + d};
        }

        @Override public Map<String, Order> orders(String client) { return new LinkedHashMap<>(own(client)); }

        private String add(String client, String side, double qty, String ex, String status, double filled) {
            String id = "S" + (++seq);
            own(client).put(id, new Order(id, side, ex, qty, filled, status));
            flags.put(id, nets(client) && !client.startsWith("F") ? "Y" : "N");
            return id;
        }

        @Override public Outcome place(String client, String side, double qty, String ex, Price price, boolean park, boolean force) {
            if ("Priority".equals(ex)) return priority(client, side, qty);
            if ("SELL".equals(side) && qty > saleable(client)["CSE".equals(ex) ? 1 : 0]) return Outcome.no("", "Saleable quantity exceeded");
            return Outcome.ok(add(client, side, qty, ex, park ? "m-parking" : isOpen ? "Accepted" : "parking", 0));
        }

        private Outcome priority(String client, String side, double qty) {
            boolean sell = "SELL".equals(side);
            if (sell && qty > saleable(client)[0]) return Outcome.no("", "Saleable quantity exceeded");
            double first = Math.min(qty, sell ? dseBidQty : bestAskQty), rest = qty - first;
            String id = add(client, side, first, "DSE", "Filled", first);
            if (rest > 0 && !(sell && bugs.contains("SN-10"))) {
                String moved = add(client, side, rest, "CSE", "Filled", rest);
                if (bugs.contains("SN-09")) flags.put(moved, "Y");
            }
            return Outcome.ok(id);
        }

        @Override public List<String> bulkSell(String client, String ex, int... qtys) {
            List<String> ids = new ArrayList<>();
            for (int q : qtys) ids.add(place(client, "SELL", q, ex, Price.HIGH, false, false).orderId);
            return ids;
        }

        private void shift(String client, double by) { drift.merge(client, by, Double::sum); }

        private static int number(String id) { return Integer.parseInt(id.substring(1)); }

        @Override public Outcome cancel(String client, String id) {
            Order o = own(client).get(id);
            if (!o.isOpen()) return Outcome.no(id, "Order is already closed");
            Collection<Order> all = own(client).values();
            if (bugs.contains("SN-01") && all.stream().anyMatch(x -> x != o && "SELL".equals(x.side) && x.isOpen())) shift(client, -o.qty);
            if (bugs.contains("SN-02") && all.stream().anyMatch(x -> "BUY".equals(x.side) && x.filled > 0 && number(x.id) > number(id))) shift(client, 50);
            if (bugs.contains("SN-03")) shift(client, -1);
            if (bugs.contains("SN-05") && rejectedModify.contains(id)) shift(client, 30);
            o.status = "Cancelled";
            return Outcome.ok(id);
        }

        @Override public Outcome modify(String client, String id, double qty, Price price, boolean bad) {
            Order o = own(client).get(id);
            if (bad) {
                rejectedModify.add(id);
                return new Outcome(false, id, "Rejected by exchange", true);
            }
            if (!o.isOpen() || qty < o.filled) return Outcome.no(id, "Quantity is below the filled quantity");
            if (qty - o.qty > saleable(client)["CSE".equals(o.exchange) ? 1 : 0]) return Outcome.no(id, "Saleable quantity exceeded");
            if (bugs.contains("SN-04") && qty != o.qty) shift(client, o.qty - qty);
            o.qty = qty;
            return Outcome.ok(id);
        }

        @Override public Outcome release(String client, String id) {
            own(client).get(id).status = "Accepted";
            return Outcome.ok(id);
        }

        @Override public void fill(String client, String id, double qty) {
            Order o = own(client).get(id);
            o.filled += qty;
            o.status = o.filled >= o.qty ? "Filled" : "Partially Filled";
        }

        @Override public void buyFill(String client, double qty, String ex) { add(client, "BUY", qty, ex, "Filled", qty); }

        @Override public String netting(String client, String id) { return flags.get(id); }

        @Override public Outcome[] race(String client, double qty, String ex, String id, double newQty) {
            if (bugs.contains("SN-06") || bugs.contains("SN-11")) {
                own(client).get(id).qty = newQty;
                return new Outcome[] {Outcome.ok(add(client, "SELL", qty, "Priority".equals(ex) ? "DSE" : ex, "Accepted", 0)), Outcome.ok(id)};
            }
            if (seq % 2 == 1) {
                Outcome sell = place(client, "SELL", qty, ex, Price.HIGH, false, false);
                return new Outcome[] {sell, modify(client, id, newQty)};
            }
            Outcome mod = modify(client, id, newQty);
            return new Outcome[] {place(client, "SELL", qty, ex, Price.HIGH, false, false), mod};
        }

        private static Quote quote(double bid, double bidQty, double ask, double askQty) {
            Quote q = new Quote();
            q.bid = bid; q.bidQty = bidQty; q.ask = ask; q.askQty = askQty;
            return q;
        }

        @Override public Map<String, Quote> quotes() {
            return Map.of("DSE", quote(100.0, --lateBid >= 0 ? 500 : dseBidQty, 100.1, bestAskQty), "CSE", quote(99.9, 1000, 100.2, 1000));
        }

        @Override public double cash(String client) { return 100000; }
        @Override public void setMode(String mode) { this.mode = mode; }
        @Override public void allowOnly(String client) { allowed = client; }

        @Override public boolean setCseParking(boolean on) {
            boolean old = parking;
            parking = on;
            return old;
        }

        @Override public void restoreSettings() { mode = "INDIVIDUAL"; allowed = null; }
        @Override public boolean marketOpen() { return isOpen; }

        void openMarket() {
            isOpen = true;
            for (Map<String, Order> m : book.values()) {
                for (Order o : m.values()) {
                    if (!"parking".equals(o.status)) continue;
                    o.status = "Accepted";
                    if (bugs.contains("SN-08")) flags.put(o.id, "Y");
                }
            }
        }

        @Override public void pause(double seconds) { }
    }

    // =========================================================================
    // 2. LIVE GATEWAY (real order window, exact order ids)
    // =========================================================================
    /** Same page script as BRIDGE_JS in scrip_netting_qa.py. Change both together. */
    static final String BRIDGE_JS = """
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
      var re = /netting[a-z_ ]*[\\s:="']*(yes|no|true|false|y|n)\\b/gi, m, t = this.innerText || '';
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
""";

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Blocked("The run was interrupted");
        }
    }

    static double num(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : 0; }
    static String text(Object o) { return o == null ? "" : String.valueOf(o); }
    static String rate(double r) { return String.format(Locale.ROOT, "%.1f", r); }
    static double round(double v, double scale) { return Math.round(v * scale) / scale; }

    static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(round(d, 100));
    }

    /** One browser window on the trade page. */
    static class Browser {
        final WebDriver driver;
        final String symbol;

        Browser(WebDriver driver, String symbol) {
            this.driver = driver;
            this.symbol = symbol;
            driver.manage().timeouts().scriptTimeout(Duration.ofSeconds(25));
        }

        Object js(String body, Object... args) {
            ((JavascriptExecutor) driver).executeScript(BRIDGE_JS);
            return ((JavascriptExecutor) driver).executeScript(body, args);
        }

        boolean yes(String body, Object... args) { return Boolean.TRUE.equals(js(body, args)); }

        Object ask(String name, Object... args) {
            ((JavascriptExecutor) driver).executeScript(BRIDGE_JS);
            Object r = ((JavascriptExecutor) driver).executeAsyncScript(
                    "var a = Array.prototype.slice.call(arguments); __SNQ." + name + ".apply(null, a);", args);
            if (r instanceof Map && ((Map<?, ?>) r).get("error") != null) {
                throw new Blocked("The platform did not answer '" + name + "': " + ((Map<?, ?>) r).get("error"));
            }
            return r;
        }

        /** Repeats a page script until it returns something other than null, false or empty text. */
        Object until(String body, double seconds, Object... args) {
            long end = System.currentTimeMillis() + (long) (seconds * 1000);
            while (true) {
                Object r = js(body, args);
                boolean hit = r != null && !Boolean.FALSE.equals(r) && !"".equals(r);
                if (hit) return r;
                if (System.currentTimeMillis() > end) return null;
                sleep(100);
            }
        }

        Map<String, Order> orders(String client) {
            Map<String, Order> out = new LinkedHashMap<>();
            for (Object row : (List<?>) ask("orders", client, symbol)) {
                Map<?, ?> m = (Map<?, ?>) row;
                Order o = new Order(text(m.get("id")), text(m.get("side")), text(m.get("exchange")), num(m.get("qty")), num(m.get("filled")), text(m.get("status")));
                o.exec = text(m.get("exec"));
                o.chain = text(m.get("chain"));
                o.remarks = text(m.get("remarks"));
                o.price = num(m.get("price"));
                out.put(o.id, o);
            }
            return out;
        }

        long now() { return (long) num(js("return Date.now();")); }

        /** Fills the order window up to the confirmation box. Returns a refusal text, or "" when ready to confirm. */
        String prepareOrder(String client, String side, double qty, String ex, double rate, boolean park, boolean force) {
            js("__SNQ.closeWindows();");
            if (!yes("return __SNQ.openForm(arguments[0], arguments[1]);", side, ex)
                    || until("return $('#order_client_code').is(':visible');", 8) == null) {
                throw new Blocked("The order window did not open");
            }
            if (!yes("return __SNQ.fillIdentity(arguments[0], arguments[1], arguments[2]);", client, symbol, ex)) {
                throw new Blocked("Exchange '" + ex + "' is not offered in the order window");
            }
            sleep(300);
            until("return __SNQ.idle();", 8);
            js("__SNQ.fillAmount(arguments[0], arguments[1], arguments[2]);", (long) qty, rate(rate), park);
            sleep(200);
            Map<?, ?> f = (Map<?, ?>) js("return __SNQ.form();");
            List<String> wrong = new ArrayList<>();
            if (!client.equals(f.get("client"))) wrong.add("client");
            if (!symbol.equals(f.get("symbol"))) wrong.add("symbol");
            if (!side.equals(f.get("side"))) wrong.add("side");
            if (!ex.equals(f.get("exchange"))) wrong.add("exchange");
            if (num(f.get("qty")) != qty) wrong.add("qty");
            if (Boolean.TRUE.equals(f.get("park")) != park) wrong.add("park");
            if (!"Priority".equals(ex) && Math.abs(num(f.get("rate")) - rate) > 0.001) wrong.add("rate");
            if (!wrong.isEmpty()) {
                throw new Blocked("The order window did not keep these values: " + String.join(", ", wrong) + ". Nothing was sent");
            }
            if (!yes("return __SNQ.submit(arguments[0]);", force)) {
                if ("SELL".equals(side) && f.get("saleable") != null && qty > num(f.get("saleable"))) {
                    return "Order window: quantity is above saleable (" + fmt(num(f.get("saleable"))) + ")";
                }
                throw new Blocked("The SELL/BUY button stayed disabled for a reason other than saleable quantity");
            }
            return confirmOrFlash();
        }

        String prepareModify(String id, double qty, double rate) {
            js("__SNQ.closeWindows(); __SNQ.openModify(arguments[0]);", id);
            if (until("var m = __SNQ.modifyForm(); return m.id === arguments[0] && m.qty > 0 && __SNQ.idle();", 10, id) == null) {
                throw new Blocked("The modify window did not load order " + id);
            }
            js("__SNQ.fillModify(arguments[0], arguments[1]);", (long) qty, String.format(Locale.ROOT, "%.2f", rate));
            sleep(200);
            Map<?, ?> f = (Map<?, ?>) js("return __SNQ.modifyForm();");
            if (num(f.get("qty")) != qty || Math.abs(num(f.get("rate")) - rate) > 0.001) {
                throw new Blocked("The modify window did not keep the new quantity or price. Nothing was sent");
            }
            return yes("return __SNQ.submitModify(false);") ? confirmOrFlash() : "Modify window: button disabled";
        }

        private String confirmOrFlash() {
            if (until("return !!__SNQ.confirmButton();", 5) != null) return "";
            String flash = text(js("return __SNQ.flash();"));
            if (!flash.isEmpty()) return flash;
            throw new Blocked("No confirmation box appeared, so nothing was sent");
        }

        /** Clicks YES (optionally at an exact clock time). Returns the log position to read the answer from. */
        long confirm(String urlPart, long atMs) {
            long mark = (long) num(js("return __SNQ.log.length;"));
            if (!yes("return __SNQ.confirmAt(arguments[0]);", atMs)) throw new Blocked("No confirmation box for " + urlPart);
            return mark;
        }

        /** Waits for the platform's reply. reason holds its message. */
        Outcome answer(String urlPart, long mark) {
            Map<?, ?> r = (Map<?, ?>) until("var part = arguments[0], x = __SNQ.log.slice(arguments[1]).filter("
                    + "function (x) { return x.url.indexOf(part) !== -1; })[0]; if (!x) return null; var t = x.text;"
                    + "try { var d = JSON.parse(t); t = d.message || (d.errors ? JSON.stringify(d.errors) : t); } catch (e) {}"
                    + "return { status: x.status, text: String(t) };", 15, urlPart, mark);
            if (r == null) throw new Blocked("No answer from " + urlPart + "; the result of this request is unknown");
            double status = num(r.get("status"));
            return new Outcome(status >= 200 && status < 300, "", text(r.get("text")), false);
        }
    }

    static class LiveGateway implements Gateway {
        final Browser main;
        Browser second;
        final String buyer, seller, password;
        final Map<String, Long> lastOrder = new HashMap<>();
        Map<String, Object> appBefore;
        String addedClient = "", mismatch = "";

        LiveGateway(WebDriver driver, Scanner sc, String symbol, String buyer, String seller, String password) {
            this.main = new Browser(driver, symbol);
            this.buyer = buyer; this.seller = seller; this.password = password;
        }

        @Override public boolean live() { return true; }
        @Override public String mismatch() { return mismatch; }

        // --- reading ---
        @Override public double[] saleable(String client) {
            Map<?, ?> r = (Map<?, ?>) main.ask("saleable", client, main.symbol);
            if (r.get("dse") == null || r.get("cse") == null) throw new Blocked("The portfolio has no " + main.symbol + " row for client " + client);
            double[] p = {num(r.get("dse")), num(r.get("cse"))};
            boolean same = r.get("windowDse") != null && r.get("windowCse") != null && p[0] == num(r.get("windowDse")) && p[1] == num(r.get("windowCse"));
            mismatch = same ? "" : "order window shows " + r.get("windowDse") + " / " + r.get("windowCse");
            return p;
        }

        @Override public Map<String, Order> orders(String client) { return main.orders(client); }

        @Override public String noNetting(String client, String ex) {
            Map<?, ?> r = (Map<?, ?>) main.ask("nets", client, main.symbol, ex);
            return r.get("unknown") != null ? null : text(r.get("reason"));
        }

        @Override public Map<String, Quote> quotes() {
            Map<?, ?> r = (Map<?, ?>) main.ask("quotes", main.symbol);
            Map<String, Quote> out = new HashMap<>();
            for (String ex : List.of("DSE", "CSE")) {
                Map<?, ?> m = (Map<?, ?>) r.get(ex);
                Quote q = new Quote();
                q.bid = num(m.get("bid")); q.bidQty = num(m.get("bidQty")); q.ask = num(m.get("ask")); q.askQty = num(m.get("askQty"));
                q.up = num(m.get("up")); q.down = num(m.get("down")); q.close = num(m.get("close")); q.last = num(m.get("last"));
                out.put(ex, q);
            }
            return out;
        }

        @Override public double cash(String client) { return num(main.ask("cash", client)); }

        @Override public String netting(String client, String id) {
            String chain = orders(client).get(id).chain;
            main.js("__SNQ.closeWindows();");
            sleep(400);
            if (!text(main.js("return __SNQ.nettingText();")).isEmpty()) throw new Blocked("An older details window would not close");
            main.js("__SNQ.details(arguments[0]);", chain);
            String flag = text(main.until("return __SNQ.nettingText();", 8));
            main.js("__SNQ.closeWindows();");
            if (flag.isEmpty()) throw new Blocked("The details of order " + id + " show no 'Netting: Y/N' text");
            return flag;
        }

        // --- prices ---
        double rate(String side, String ex, Price price) {
            Quote q = quotes().get("Priority".equals(ex) ? "DSE" : ex);
            // Besides the circuit limits, prices more than about 10% from the last trade are rejected
            double top = q.last > 0 ? Math.min(q.up, Math.floor(q.last * 11 + 1e-6) / 10 - TICK) : q.up;
            double bottom = q.last > 0 ? Math.max(q.down, Math.ceil(q.last * 9 - 1e-6) / 10 + TICK) : q.down;
            if (price == Price.HIGH || price == Price.HIGH_ALT) {
                double r = top - (price == Price.HIGH_ALT ? TICK : 0);
                if (q.up == 0 || r <= q.bid) throw new Blocked(ex + ": no price above the market is available (limit " + fmt(top) + ", bid " + q.bid + ")");
                return round(r, 10);
            }
            if (price == Price.LOW) {
                if (q.down == 0 || (q.ask > 0 && bottom >= q.ask)) throw new Blocked(ex + ": no price below the market is available");
                return round(bottom, 10);
            }
            // TOUCH: alone at the front of the queue, so our counterparty trades with this order
            boolean sell = "SELL".equals(side);
            double idle = q.last > 0 ? q.last : q.close;
            double r = sell ? (q.ask > 0 ? q.ask - TICK : q.bid > 0 ? q.bid + TICK : idle)
                            : (q.bid > 0 ? q.bid + TICK : q.ask > 0 ? q.ask - TICK : idle);
            r = round(r, 10);
            boolean ok = sell ? r > q.bid : q.ask == 0 || r < q.ask;
            if (r <= 0 || !ok) throw new Blocked(ex + ": bid and ask are one tick apart, so a private fill cannot be arranged. Try another symbol");
            return r;
        }

        // --- orders ---
        private void waitTurn(String client, String side) {
            long left = lastOrder.getOrDefault(client + "|" + side, 0L) + ORDER_GAP_MS - System.currentTimeMillis();
            if (left > 0) sleep(left);
        }

        private Outcome newOrder(String client, String side, double qty, Set<String> before) {
            long end = System.currentTimeMillis() + 12000;
            Order seen = null;
            while (System.currentTimeMillis() < end) {
                seen = null;
                for (Order o : orders(client).values()) {
                    if (before.contains(o.id) || !o.side.equals(side)) continue;
                    if (seen == null || (seen.qty != qty && o.qty == qty)) seen = o;
                }
                if (seen != null && !Set.of("pending", "offline").contains(seen.status.toLowerCase(Locale.ROOT))) break;
                sleep(100);
            }
            if (seen == null) throw new Blocked("The order was sent but never appeared in the order terminal");
            if ("rejected".equalsIgnoreCase(seen.status)) return new Outcome(false, seen.id, seen.remarks.isEmpty() ? "Rejected" : seen.remarks, true);
            return Outcome.ok(seen.id);
        }

        @Override public Outcome place(String client, String side, double qty, String ex, Price price, boolean park, boolean force) {
            return placeAt(client, side, qty, ex, "Priority".equals(ex) ? 0 : rate(side, ex, price), park, force);
        }

        private Outcome placeAt(String client, String side, double qty, String ex, double rate, boolean park, boolean force) {
            Set<String> before = new HashSet<>(orders(client).keySet());
            waitTurn(client, side);
            String refusal = main.prepareOrder(client, side, qty, ex, rate, park, force);
            if (!refusal.isEmpty()) return Outcome.no("", refusal);
            long mark = main.confirm("orders/neworder", 0);
            lastOrder.put(client + "|" + side, System.currentTimeMillis());
            Outcome a = main.answer("orders/neworder", mark);
            return a.ok ? newOrder(client, side, qty, before) : Outcome.no("", a.reason);
        }

        /** Uploads one bulk order file. Each sell gets its own price, so the ids come back in file order. */
        @Override public List<String> bulkSell(String client, String ex, int... qtys) {
            Set<String> before = new HashSet<>(orders(client).keySet());
            String[] symbol = main.symbol.split("\\.");
            StringBuilder csv = new StringBuilder("client code,symbol,board,order side,qty,price,exchange\r\n");
            double high = rate("SELL", ex, Price.HIGH);
            List<String> prices = new ArrayList<>();
            for (int q : qtys) {
                prices.add(Scrip_Netting_QA.rate(high - prices.size() * TICK));
                csv.append(String.join(",", client, symbol[0], symbol[1], "SELL", String.valueOf(q), prices.get(prices.size() - 1), ex)).append("\r\n");
            }
            waitTurn(client, "SELL");
            main.ask("bulk", csv.toString());
            lastOrder.put(client + "|SELL", System.currentTimeMillis());
            Map<String, Order> fresh = new LinkedHashMap<>(); // by price
            long end = System.currentTimeMillis() + 60000;
            while (System.currentTimeMillis() < end && fresh.size() < qtys.length) {
                sleep(500);
                fresh.clear();
                for (Order o : orders(client).values()) {
                    if (!before.contains(o.id) && "SELL".equals(o.side) && o.exchange.equals(ex) && !"pending".equalsIgnoreCase(o.status)) fresh.put(Scrip_Netting_QA.rate(o.price), o);
                }
            }
            List<String> ids = new ArrayList<>(), closed = new ArrayList<>();
            for (Order o : fresh.values()) if (!o.isOpen()) closed.add(o.id + " is " + o.status + " " + o.remarks);
            for (String price : prices) if (fresh.containsKey(price)) ids.add(fresh.get(price).id);
            if (ids.size() == qtys.length && closed.isEmpty()) return ids;
            for (Order o : fresh.values()) if (o.isOpen()) cancel(client, o.id);
            throw new Blocked("The bulk upload gave " + ids.size() + " of " + qtys.length + " sells within 60 seconds. " + String.join("; ", closed)
                    + " Check client " + client + " for open orders before the next run");
        }

        private Order waitOrder(String client, String id, Predicate<Order> test) {
            long end = System.currentTimeMillis() + 12000;
            while (System.currentTimeMillis() < end) {
                Order o = orders(client).get(id);
                if (o != null && test.test(o)) return o;
                sleep(150);
            }
            return null;
        }

        /**
         * Sends the request behind a YES button. The box itself is not used: when YES is clicked before the box has finished
         * opening, the page opens no further cancel or release box until it is reloaded.
         */
        private Outcome send(String script, String url, String id) {
            long mark = (long) num(main.js("return __SNQ.log.length;"));
            main.js(script, id);
            return main.answer(url, mark);
        }

        @Override public Outcome cancel(String client, String id) {
            Outcome a = send("processCancelOrder([arguments[0]]);", "orders/cancel_order", id);
            if (a.ok && waitOrder(client, id, o -> !o.isOpen()) == null) {
                return Outcome.no(id, "Cancel was accepted but the order is still open (" + a.reason + ")");
            }
            return new Outcome(a.ok, id, a.reason, false);
        }

        @Override public Outcome release(String client, String id) {
            Outcome a = send("$.post('orders/unpark_order', { device: user_device, order_ids: [arguments[0]] });", "orders/unpark_order", id);
            if (a.ok && waitOrder(client, id, o -> !PARKED.contains(o.status.toLowerCase(Locale.ROOT))) == null) {
                return Outcome.no(id, "The order is still parked after release");
            }
            return new Outcome(a.ok, id, a.reason, false);
        }

        private Outcome modifyResult(String client, Order before, double qty, double rate) {
            Predicate<Order> changed = o -> o.qty == qty && Math.abs(o.price - rate) < 0.001;
            Predicate<Order> rejected = o -> "rejected".equalsIgnoreCase(o.exec);
            Order o = waitOrder(client, before.id, x -> changed.test(x) || (rejected.test(x) && !rejected.test(before)));
            if (o != null && changed.test(o) && !rejected.test(o)) return Outcome.ok(before.id);
            return new Outcome(false, before.id, o != null && !o.remarks.isEmpty() ? o.remarks : "The modify did not take effect", o != null);
        }

        @Override public Outcome modify(String client, String id, double qty, Price price, boolean bad) {
            Order before = orders(client).get(id);
            double r = rate("SELL", before.exchange, price), up = quotes().get(before.exchange).up;
            // bad: the circuit limit when that is too far from the last trade, then off the tick, then above the circuit limit
            double[] rates = !bad ? new double[] {r} : new double[] {up > r + 1.5 * TICK ? up : 0, round(r - TICK / 2, 100), round(r * 1.5, 10)};
            Outcome last = Outcome.no(id, "No modify was sent");
            for (double rate : rates) {
                if (rate == 0) continue;
                String refusal;
                try {
                    refusal = main.prepareModify(id, qty, rate);
                } catch (Blocked e) { // the window itself refused the price, so nothing was sent
                    if (!bad) throw e;
                    refusal = e.getMessage();
                }
                if (!refusal.isEmpty()) {
                    last = Outcome.no(id, refusal);
                    continue;
                }
                Outcome a = main.answer("orders/modify_order", main.confirm("orders/modify_order", 0));
                last = a.ok ? modifyResult(client, before, qty, rate) : Outcome.no(id, a.reason);
                if (last.ok || last.exchangeRejected) return last;
            }
            return last;
        }

        @Override public void fill(String client, String id, double qty) {
            Order o = orders(client).get(id);
            String side = "SELL".equals(o.side) ? "BUY" : "SELL", other = "BUY".equals(side) ? buyer : seller;
            if (other.isEmpty() || other.equals(client)) throw new Blocked("No counterparty client is set for the " + side + " side");
            Outcome r = placeAt(other, side, qty, o.exchange, o.price, false, false);
            if (!r.ok) throw new Blocked("Counterparty " + side + " failed: " + r.reason);
            if (waitOrder(client, id, x -> x.filled >= o.filled + qty) == null) {
                if (orders(other).get(r.orderId).isOpen()) cancel(other, r.orderId);
                throw new Blocked("The counterparty order did not trade with the test order");
            }
            if (orders(client).get(id).filled != o.filled + qty) {
                throw new Blocked("Someone else also traded with the test order, so the quantities no longer match the test");
            }
        }

        @Override public void buyFill(String client, double qty, String ex) {
            Outcome r = place(client, "BUY", qty, ex, Price.TOUCH, false, false);
            if (!r.ok) throw new Blocked("The setup buy was refused: " + r.reason);
            try {
                fill(client, r.orderId, qty);
            } catch (Blocked e) {
                if (orders(client).get(r.orderId).isOpen()) cancel(client, r.orderId);
                throw e;
            }
        }

        @Override public boolean offersBids(String client) { return !buyer.isEmpty() && !buyer.equals(client); }

        @Override public List<List<String>> offerBids(String client) {
            List<List<String>> placed = new ArrayList<>();
            if (!offersBids(client)) return placed;
            for (String ex : List.of("DSE", "CSE")) {
                Quote q = quotes().get(ex);
                boolean dse = "DSE".equals(ex);
                if (q.bid > 0 && (dse ? q.bidQty > 0 && q.bidQty < 80 : q.bidQty >= 80)) continue;
                Outcome o = place(buyer, "BUY", dse ? 30 : 80, ex, Price.TOUCH, false, false);
                if (!o.orderId.isEmpty()) placed.add(List.of(buyer, o.orderId));
                if (o.ok) continue;
                for (List<String> b : placed) if (orders(buyer).get(b.get(1)).isOpen()) cancel(buyer, b.get(1));
                throw new Blocked("Client " + buyer + " could not place the " + ex + " bid: " + o.reason);
            }
            return placed;
        }

        private Browser secondBrowser() {
            if (second != null) return second;
            WebDriver first = main.driver, drv = OMSwebmain.createDriver();
            String user = env("OMS_USERNAME_2", ""), pwd = env("OMS_PASSWORD_2", "");
            URI at = URI.create(first.getCurrentUrl());
            String site = at.getScheme() + "://" + at.getAuthority();
            try {
                drv.get(site);
                if (!user.isEmpty() && !pwd.isEmpty()) {
                    drv.findElement(By.id("username")).sendKeys(user);
                    drv.findElement(By.id("password")).sendKeys(pwd);
                    drv.findElement(By.xpath("//button[normalize-space()='Login']")).click();
                    sleep(1500);
                    ((JavascriptExecutor) drv).executeScript("var b = document.getElementById('continue_to_force_login'); if (b) b.click();");
                    sleep(1000);
                } else {
                    for (Cookie c : first.manage().getCookies()) {
                        drv.manage().addCookie(new Cookie.Builder(c.getName(), c.getValue()).path(c.getPath()).isSecure(c.isSecure()).build());
                    }
                    drv.get(first.getCurrentUrl());
                }
                OMSweb_Trade.navigateToTradePage(drv, new WebDriverWait(drv, Duration.ofSeconds(10)), true);
                Browser b = new Browser(drv, main.symbol);
                if (b.until("return typeof modify_order_window === 'function';", 15) == null) {
                    throw new Blocked("The second browser did not reach the trade page. Set OMS_USERNAME_2 and OMS_PASSWORD_2");
                }
                second = b;
                return b;
            } catch (RuntimeException e) {
                drv.quit();
                throw e instanceof Blocked ? e : new Blocked("The second browser failed: " + e.getMessage());
            }
        }

        /** Both requests wait at their confirmation box, then both browsers click YES at the same clock time. */
        @Override public Outcome[] race(String client, double qty, String ex, String id, double newQty) {
            Browser other = secondBrowser();
            Map<String, Order> before = orders(client);
            double sellRate = "Priority".equals(ex) ? 0 : rate("SELL", ex, Price.HIGH), modRate = rate("SELL", before.get(id).exchange, Price.HIGH);
            waitTurn(client, "SELL");
            String refusal = main.prepareOrder(client, "SELL", qty, ex, sellRate, false, false);
            if (refusal.isEmpty()) refusal = other.prepareModify(id, newQty, modRate);
            if (!refusal.isEmpty()) throw new Blocked("A request was refused before the race started: " + refusal);
            long at = main.now() + 1500;
            long m1 = main.confirm("orders/neworder", at), m2 = other.confirm("orders/modify_order", at);
            if (main.now() >= at) throw new Blocked("The browsers were too slow to fire at the same moment");
            lastOrder.put(client + "|SELL", System.currentTimeMillis() + 1500);
            Outcome a1 = main.answer("orders/neworder", m1), a2 = other.answer("orders/modify_order", m2);
            Outcome sell = a1.ok ? newOrder(client, "SELL", qty, before.keySet()) : Outcome.no("", a1.reason);
            Outcome mod = a2.ok ? modifyResult(client, before.get(id), newQty, modRate) : Outcome.no(id, a2.reason);
            return new Outcome[] {sell, mod};
        }

        // --- RMS settings (shared by everyone on this server) ---
        private static final String[] NETTING_KEYS = {"DAY_NETTING_SETTINGS", "ALLOW_Z_AND_SPOT_NETTING", "IS_DSE_DAY_NETTING_ENABLED", "IS_CSE_DAY_NETTING_ENABLED"};
        private static final String READ_APP_JS = """
                var out = {};
                document.querySelectorAll('tr').forEach(function (r) {
                    ['DAY_NETTING_SETTINGS', 'ALLOW_Z_AND_SPOT_NETTING', 'IS_DSE_DAY_NETTING_ENABLED', 'IS_CSE_DAY_NETTING_ENABLED', 'IS_CSE_PARKING'].forEach(function (k) {
                        if ((r.innerText || '').indexOf(k) === -1) return;
                        var s = r.querySelector('select'), c = r.querySelector('input[type=checkbox]');
                        if (s && s.selectedIndex >= 0) out[k] = s.options[s.selectedIndex].text.trim(); else if (c) out[k] = c.checked;
                    });
                });
                return out;""";

        private Map<String, Object> readApp() {
            RMS.navigateToApplicationSettings(main.driver);
            Map<String, Object> app = new LinkedHashMap<>();
            ((Map<?, ?>) ((JavascriptExecutor) main.driver).executeScript(READ_APP_JS)).forEach((k, v) -> app.put(text(k), v));
            List<String> missing = new ArrayList<>(Arrays.asList(NETTING_KEYS));
            missing.removeAll(app.keySet());
            if (!missing.isEmpty()) throw new Blocked("RMS settings could not be read (" + String.join(", ", missing) + "), so they were not changed");
            return app;
        }

        private void writeMode(String mode, Map<String, Object> app) {
            RMS.configureAllApplicationSettings(main.driver, RMS.NettingMode.fromString(mode), Boolean.TRUE.equals(app.get("IS_DSE_DAY_NETTING_ENABLED")),
                    Boolean.TRUE.equals(app.get("IS_CSE_DAY_NETTING_ENABLED")), Boolean.TRUE.equals(app.get("ALLOW_Z_AND_SPOT_NETTING")), password);
        }

        @Override public void setMode(String mode) {
            Map<String, Object> app = readApp();
            if (appBefore == null) appBefore = app;
            writeMode(mode, app);
            String now = text(readApp().get("DAY_NETTING_SETTINGS")).toUpperCase(Locale.ROOT);
            RMS.returnToTradePortal(main.driver);
            if (!now.startsWith(mode)) throw new Blocked("DAY_NETTING_SETTINGS is still " + now);
        }

        @Override public void allowOnly(String client) {
            WebDriver d = main.driver;
            try {
                if (!RMS.switchClientsList(d, true)) throw new Blocked("Clients Day Netting List could not be set to Allowed");
                if (!RMS.isClientPresentInList(d, client, true)) {
                    RMS.addClientToRiskList(d, client, true, password);
                    addedClient = client;
                    if (!RMS.isClientPresentInList(d, client, true)) throw new Blocked("Client " + client + " could not be added to the Allowed list");
                }
            } finally {
                RMS.returnToTradePortal(d);
            }
        }

        @Override public boolean setCseParking(boolean on) {
            WebDriver d = main.driver;
            Map<String, Object> app = readApp();
            try {
                if (!app.containsKey("IS_CSE_PARKING")) throw new Blocked("IS_CSE_PARKING is not on the RMS application settings page");
                boolean old = Boolean.TRUE.equals(app.get("IS_CSE_PARKING"));
                if (old != on) {
                    ((JavascriptExecutor) d).executeScript("""
                            var row = Array.from(document.querySelectorAll('tr')).find(function (r) { return (r.innerText || '').indexOf('IS_CSE_PARKING') !== -1; });
                            row.querySelector('input[type=checkbox]').click();
                            Array.from(document.querySelectorAll('button, a.btn')).find(function (b) { return (b.innerText || '').trim().toLowerCase().indexOf('save changes') !== -1; }).click();""");
                    RMS.submitPasswordAuthentication(d, password);
                    sleep(1200);
                    if (Boolean.TRUE.equals(readApp().get("IS_CSE_PARKING")) != on) throw new Blocked("IS_CSE_PARKING did not change");
                }
                return old;
            } finally {
                RMS.returnToTradePortal(d);
            }
        }

        @Override public void restoreSettings() {
            WebDriver d = main.driver;
            if (!addedClient.isEmpty()) {
                RMS.removeClientFromRiskList(d, addedClient, true, password);
                if (RMS.isClientPresentInList(d, addedClient, true)) throw new IllegalStateException("client " + addedClient + " is still on the Allowed list");
                addedClient = "";
            }
            if (appBefore != null) {
                writeMode(text(appBefore.get("DAY_NETTING_SETTINGS")), appBefore);
                Map<String, Object> now = readApp();
                if (!now.entrySet().containsAll(appBefore.entrySet())) throw new IllegalStateException("RMS settings are now " + now + ", they were " + appBefore);
                appBefore = null;
            }
            RMS.returnToTradePortal(d);
        }

        @Override public boolean marketOpen() {
            LocalDateTime now = LocalDateTime.now(DHAKA);
            String t = now.format(DateTimeFormatter.ofPattern("HH:mm"));
            return now.getDayOfWeek() != DayOfWeek.FRIDAY && now.getDayOfWeek() != DayOfWeek.SATURDAY
                    && env("SN_MARKET_OPEN", "10:00").compareTo(t) <= 0 && t.compareTo(env("SN_MARKET_CLOSE", "14:20")) < 0;
        }

        @Override public void pause(double seconds) { sleep((long) (seconds * 1000)); }

        void close() {
            if (second != null) second.driver.quit();
            second = null;
        }
    }

    // =========================================================================
    // 3. SCENARIO RUN CONTEXT
    // =========================================================================
    static class Setup {
        final String main, foreign;
        final List<String> fresh;
        final boolean allowSettings;
        final Properties state;

        Setup(String main, List<String> fresh, String foreign, boolean allowSettings, Properties state) {
            this.main = main; this.fresh = fresh; this.foreign = foreign; this.allowSettings = allowSettings; this.state = state;
        }
    }

    static class Step {
        final String name, expected, actual, status;
        Step(String name, String expected, String actual, String status) {
            this.name = name; this.expected = expected; this.actual = actual; this.status = status;
        }
    }

    static String show(double[] p) { return fmt(p[0]) + " / " + fmt(p[1]); }
    static String today() { return LocalDateTime.now(DHAKA).toLocalDate().toString(); }

    static final Pattern SALEABLE_WORDS = Pattern.compile("saleable|sellable|share|holding|quantity|qty|insufficient|exceed|stock|balance", Pattern.CASE_INSENSITIVE);

    static class Run {
        final Gateway gw;
        final Setup setup;
        final String sid, title;
        final List<Step> steps = new ArrayList<>();
        final Set<List<String>> mine = new LinkedHashSet<>(); // client, order id
        final Map<String, Double> extra = new HashMap<>(); // client, matured shares above the document's 100
        String note = "", forced = "";
        static final String UNREAD = "The RMS netting settings could not be read, so they were not checked.";

        Run(Gateway gw, Setup setup, String sid, String title) {
            this.gw = gw; this.setup = setup; this.sid = sid; this.title = title;
        }

        // --- recording ---
        boolean check(String name, String expected, String actual, boolean ok) {
            steps.add(new Step(name, expected, actual, ok ? PASS : FAIL));
            return ok;
        }

        double extra(String client) { return extra.getOrDefault(client, 0.0); }

        /** The document starts from 100 matured shares. A client with more keeps the surplus in every expected number. */
        void matured(String client, double shares) {
            if (extra.put(client, shares - MATURE) == null && shares > MATURE) {
                addNote("Client " + client + " starts with " + fmt(shares) + " matured shares, not 100, so expected numbers are " + fmt(shares - MATURE) + " above the document's.");
            }
        }

        /** own/other are the document's numbers, the traded exchange first. */
        boolean expect(String name, String client, String ex, double own, double other) {
            return expectExact(name, client, ex, own + extra(client), other + extra(client));
        }

        /** Portfolio must settle on own/other and stay there for two reads. */
        boolean expectExact(String name, String client, String ex, double own, double other) {
            double[] want = "DSE".equals(ex) ? new double[] {own, other} : new double[] {other, own}, got = want;
            int hits = 0;
            for (int i = 0; i < (gw.live() ? 30 : 1) && hits < 2; i++) {
                if (i > 0) gw.pause(0.4);
                got = gw.saleable(client);
                hits = Arrays.equals(got, want) && gw.mismatch().isEmpty() ? hits + 1 : 0;
            }
            String extra = gw.mismatch();
            return check(name, show(want), show(got) + (extra.isEmpty() ? "" : " (" + extra + ")"), Arrays.equals(got, want) && extra.isEmpty());
        }

        void refused(String name, Outcome o) {
            if (o.ok) check(name, "refused", "accepted as " + o.orderId, false);
            else steps.add(new Step(name, "refused", "refused: " + o.reason, SALEABLE_WORDS.matcher(o.reason).find() ? PASS : REVIEW));
        }

        void track(String client, Outcome o) {
            if (!o.orderId.isEmpty()) mine.add(List.of(client, o.orderId));
        }

        // --- actions that must work for the test to mean anything ---
        String own(String client, Outcome o, String what) {
            track(client, o);
            if (!o.ok) throw new Blocked(what + " was refused: " + o.reason);
            return o.orderId;
        }

        Outcome place(String client, String side, double qty, String ex, Price price) { return gw.place(client, side, qty, ex, price, false, false); }

        String sell(String client, double qty, String ex, Price price, boolean park) {
            return own(client, gw.place(client, "SELL", qty, ex, price, park, false), "Sell " + fmt(qty) + " on " + ex);
        }

        String sell(String client, double qty, String ex) { return sell(client, qty, ex, Price.HIGH, false); }

        /** Refused by the order window, and by the server when the disabled button is bypassed. */
        void trySell(String name, String client, double qty, String ex) {
            for (boolean force : new boolean[] {false, true}) {
                Outcome o = gw.place(client, "SELL", qty, ex, Price.HIGH, false, force);
                track(client, o);
                refused(name + (force ? " (server, button bypassed)" : " (order window)"), o);
            }
        }

        void must(Outcome o, String what) { check(what, "accepted", o.ok ? "accepted" : "refused: " + o.reason, o.ok); }
        void cancel(String client, String id, String what) { must(gw.cancel(client, id), what); }
        void cancel(String client, String id) { cancel(client, id, "Cancel"); }

        void flag(String name, String client, String id, String want) {
            String got = gw.netting(client, id);
            check(name, "Netting: " + want, "Netting: " + got, want.equals(got));
        }

        // --- clients ---
        boolean idle(String client) { return gw.orders(client).values().stream().noneMatch(Order::isOpen); }

        private Set<String> pool(boolean mainFirst) {
            Set<String> pool = new LinkedHashSet<>();
            if (mainFirst) pool.add(setup.main);
            pool.addAll(setup.fresh);
            pool.add(setup.main);
            return pool;
        }

        /** A client with equal saleable of at least 100 that has not traded today. The main client is kept for the 200 / 100 tests. */
        String fresh(String notThis, boolean mainFirst) { return clean(notThis, mainFirst, false, ""); }

        /** Same, for a client whose buy on this exchange must become saleable today. */
        String freshNetting(String ex, boolean mainFirst) { return clean("", mainFirst, false, ex); }

        /** Empty when RMS lets this client net on this exchange. */
        private String noNetting(String client, String ex) {
            String why = gw.noNetting(client, ex);
            if (why == null && !note.contains(UNREAD)) addNote(UNREAD);
            return why == null ? "" : why;
        }

        /** The starting position. When it is not reached, the test itself never began. */
        void start(String name, String client, String ex, double own, double other) {
            if (expect(name, client, ex, own, other)) return;
            Step s = steps.remove(steps.size() - 1);
            steps.add(new Step(s.name, s.expected, s.actual, BLOCKED));
            throw new Blocked("Stopped at the start: the setup buy filled, but the shares did not become saleable. No sell of this test was placed, so it says nothing yet about \"" + title + "\"");
        }

        /** soldOk also takes a client that only sold today, for tests that ask for no buy today. */
        String clean(String notThis, boolean mainFirst, boolean soldOk, String netEx) {
            List<String> off = new ArrayList<>();
            for (String c : pool(mainFirst)) {
                if (c.equals(notThis)) continue;
                double[] p = gw.saleable(c);
                if (p[0] < MATURE || p[0] != p[1] || gw.orders(c).values().stream().anyMatch(o -> o.isOpen() || (o.filled > 0 && !(soldOk && "SELL".equals(o.side))))) continue;
                String why = netEx.isEmpty() ? "" : noNetting(c, netEx);
                if (!why.isEmpty()) {
                    if (!off.contains(why)) off.add(why);
                    continue;
                }
                matured(c, p[0]);
                return c;
            }
            if (!off.isEmpty()) throw new Blocked("No order was placed: shares bought today on " + netEx + " would not become saleable. " + String.join("; ", off) + ". See RMS, Netting");
            throw new Blocked("This needs a client with at least 100 shares and no trades today in this symbol. Add one to the other clients");
        }

        /** More sold than bought today on one exchange: a new buy would first cover that, so the client is no clean start. */
        private boolean oversold(String client) {
            Collection<Order> all = gw.orders(client).values();
            return List.of("DSE", "CSE").stream().anyMatch(ex -> all.stream().filter(o -> o.exchange.equals(ex))
                    .mapToDouble(o -> "BUY".equals(o.side) ? o.filled : -o.filled).sum() < 0);
        }

        /** A client 100 higher on the traded exchange (200 / 100 in the document), buying the missing shares when that is enough. */
        String bought(String ex) {
            List<String> seen = new ArrayList<>();
            for (String c : pool(true)) {
                if (!idle(c)) {
                    seen.add(c + " has open orders");
                    continue;
                }
                if (oversold(c)) {
                    seen.add(c + " has sold more than it bought today");
                    continue;
                }
                double[] p = gw.saleable(c);
                double own = "DSE".equals(ex) ? p[0] : p[1], other = "DSE".equals(ex) ? p[1] : p[0];
                if (other >= MATURE && own >= other && own <= other + MATURE) {
                    String why = noNetting(c, ex);
                    if (!why.isEmpty()) {
                        seen.add(why);
                        continue;
                    }
                    matured(c, other);
                    if (own < other + MATURE) gw.buyFill(c, other + MATURE - own, ex);
                    start("Start: client " + c, c, ex, 2 * MATURE, MATURE);
                    return c;
                }
                seen.add(c + " is at " + show(p));
            }
            throw new Blocked("No client can start 100 higher on " + ex + " than on the other exchange: " + String.join("; ", seen));
        }

        String foreign() {
            if (setup.foreign.isEmpty()) throw new Blocked("SN_FOREIGN_CLIENT is not set");
            return setup.foreign;
        }

        void needsSettings() {
            if (!setup.allowSettings) throw new Blocked("Changes RMS settings for everyone on this server. Allow it when starting the run");
        }

        void needsOpen() {
            if (!gw.marketOpen()) throw new Blocked("The market is closed");
        }

        void addNote(String text) { note = (note + " " + text).trim(); }

        void cleanup() {
            List<String> left = new ArrayList<>();
            for (List<String> m : mine) {
                try {
                    Order o = gw.orders(m.get(0)).get(m.get(1));
                    if (o != null && o.isOpen() && !gw.cancel(m.get(0), m.get(1)).ok) left.add(m.get(1));
                } catch (RuntimeException e) {
                    left.add(m.get(1) + " (" + e.getMessage() + ")");
                }
            }
            if (!left.isEmpty()) addNote("STILL OPEN, cancel by hand: " + String.join(", ", left));
        }

        private boolean any(String status) { return steps.stream().anyMatch(s -> s.status.equals(status)); }

        String status() {
            if (any(FAIL)) return FAIL;
            if (!forced.isEmpty()) return forced;
            return any(REVIEW) ? REVIEW : steps.isEmpty() ? BLOCKED : PASS;
        }
    }

    // =========================================================================
    // 4. SCENARIOS FROM THE QA DOCUMENT
    // =========================================================================
    static void sn01(Run r, String ex) {
        String c = r.bought(ex);
        List<String> ids = r.gw.bulkSell(c, ex, 100, 100);
        for (String id : ids) r.mine.add(List.of(c, id));
        r.expect("1. Two sells of 100", c, ex, 0, 0);
        r.cancel(c, ids.get(1), "2. Cancel the second");
        r.expect("2. After the cancel", c, ex, 100, 100);
    }

    static void sn02(Run r, String ex) {
        String c = r.freshNetting(ex, "DSE".equals(ex));
        String id = r.sell(c, 80, ex, Price.HIGH, true);
        r.expect("1. Parked sell of 80", c, ex, 20, 20);
        r.gw.buyFill(c, 50, ex);
        r.must(r.gw.release(c, id), "3. Release the sell");
        r.expect("3. After the release", c, ex, 70, 70);
        r.cancel(c, id, "4. Cancel the sell");
        r.expect("4. After the cancel", c, ex, 150, 100);
    }

    static void sn03(Run r, String ex) {
        String c = r.bought(ex);
        for (int n = 1; n <= repeats; n++) {
            r.cancel(c, r.sell(c, 150, ex), "Round " + n + ": cancel at once");
            if (!r.expect("Round " + n + ": after the cancel", c, ex, 200, 100)) break;
        }
    }

    static void sn04a(Run r, String ex) {
        String c = r.bought(ex), id = r.sell(c, 80, ex);
        r.expect("1. Sell 80", c, ex, 120, 100);
        r.must(r.gw.modify(c, id, 150), "2. Modify to 150");
        r.expect("2. After 150", c, ex, 50, 50);
        r.must(r.gw.modify(c, id, 60), "3. Modify to 60");
        r.expect("3. After 60", c, ex, 140, 100);
    }

    static void sn04b(Run r, String ex) {
        String c = r.bought(ex), id = r.sell(c, 80, ex, Price.TOUCH, false);
        r.gw.fill(c, id, 50);
        r.expect("1. Sell 80, 50 filled", c, ex, 120, 100);
        r.must(r.gw.modify(c, id, 150), "2. Modify to 150");
        r.expect("2. After 150", c, ex, 50, 50);
        if (r.gw.orders(c).get(id).filled != 50) throw new Blocked("More than 50 shares were filled, so step 3 does not apply");
        r.cancel(c, id, "3. Cancel the rest");
        r.expect("3. After the cancel", c, ex, 150, 100);
    }

    static void sn05(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 150, "DSE");
        Outcome o = r.gw.modify(c, id, 180, Price.HIGH, true);
        if (!o.exchangeRejected) throw new Blocked("The exchange did not reject the modify (" + (o.ok ? "accepted" : o.reason) + ")");
        r.expect("2. After the rejected modify", c, "DSE", 50, 50);
        r.cancel(c, id, "3. Cancel");
        r.expect("3. After the cancel", c, "DSE", 200, 100);
    }

    static void raceChecks(Run r, String c, String tag) {
        double low = Double.MAX_VALUE;
        for (int i = 0; i < (r.gw.live() ? 5 : 1); i++) {
            double[] p = r.gw.saleable(c);
            low = Math.min(low, Math.min(p[0], p[1]));
        }
        r.check(tag + "Saleable never below 0", ">= 0", fmt(low), low >= 0);
    }

    static void sn06(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 50, "DSE");
        r.expect("1. Sell 50", c, "DSE", 150, 100);
        Outcome[] o = r.gw.race(c, 150 + r.extra(c), "DSE", id, 200 + r.extra(c)); // each fits alone, both together do not
        r.track(c, o[0]);
        raceChecks(r, c, "2. ");
        String won = "new sell " + (o[0].ok ? "accepted" : "refused") + ", modify " + (o[1].ok ? "accepted" : "refused");
        if (!r.check("2. Only one goes through", "one accepted, one refused", won, o[0].ok != o[1].ok)) return;
        String error = (o[0].ok ? o[1] : o[0]).reason;
        r.check("2. The other shows an error", "error text", error.isEmpty() ? "none" : error, !error.isEmpty());
        r.expectExact("2. Everything is now on sale", c, "DSE", 0, 0);
    }

    static void sn07(Run r) {
        String c = r.foreign();
        double[] start = r.gw.saleable(c);
        if (start[0] < MATURE || start[0] != start[1] || !r.idle(c)) {
            throw new Blocked("Foreign client " + c + " must have at least 100 shares, the same on DSE and CSE, and no open orders");
        }
        r.matured(c, start[0]);
        r.gw.buyFill(c, 100, "DSE");
        r.expect("1. After buying 100", c, "DSE", 100, 100);
        r.trySell("2. Sell " + fmt(150 + r.extra(c)), c, 150 + r.extra(c), "DSE");
        Outcome o = r.place(c, "SELL", 100, "DSE", Price.HIGH);
        r.track(c, o);
        r.must(o, "3. Sell 100");
        if (o.ok) r.flag("3. Order details", c, o.orderId, "N");
    }

    static void sn08(Run r) {
        Properties s = r.setup.state;
        if (today().equals(s.getProperty("SN-08.date"))) {
            if (!r.gw.marketOpen()) throw new Blocked("Orders are parked. Run SN-08 again after the market opens");
            for (String who : List.of("foreign", "normal")) {
                String c = s.getProperty("SN-08." + who + ".client"), id = s.getProperty("SN-08." + who + ".order");
                r.mine.add(List.of(c, id));
                r.flag("2. " + ("foreign".equals(who) ? "Foreign" : "Normal") + " client " + c, c, id, "foreign".equals(who) ? "N" : "Y");
            }
            s.keySet().removeIf(k -> k.toString().startsWith("SN-08."));
            return;
        }
        if (r.gw.marketOpen()) throw new Blocked("Step 1 must run before the market opens");
        String foreign = r.foreign(), a = r.sell(foreign, 10, "DSE"), b = r.sell(r.setup.main, 10, "DSE");
        r.mine.clear(); // they must stay parked until the market opens
        s.setProperty("SN-08.date", today());
        s.setProperty("SN-08.foreign.client", foreign);
        s.setProperty("SN-08.foreign.order", a);
        s.setProperty("SN-08.normal.client", r.setup.main);
        s.setProperty("SN-08.normal.order", b);
        r.forced = PENDING;
        r.note = "Both sells are parked. Run SN-08 again after the market opens";
    }

    static Order waitMoved(Run r, String c, Set<String> before, String side, String firstEx) {
        for (int i = 0; i < (r.gw.live() ? 60 : 1); i++) {
            Order moved = null;
            for (Order o : r.gw.orders(c).values()) {
                if (before.contains(o.id) || !o.side.equals(side)) continue;
                r.mine.add(List.of(c, o.id));
                if (moved == null && !o.exchange.equals(firstEx)) moved = o;
            }
            if (moved != null) return moved;
            r.gw.pause(0.5);
        }
        return null;
    }

    static void sn09(Run r) {
        r.needsOpen();
        for (boolean foreign : new boolean[] {true, false}) {
            String who = foreign ? "Foreign" : "Normal", c = foreign ? r.foreign() : r.setup.main;
            Quote dse = r.gw.quotes().get("DSE"), cse = r.gw.quotes().get("CSE");
            if (dse.ask == 0 || cse.ask == 0 || dse.ask == cse.ask) {
                throw new Blocked("One exchange must have the better ask (DSE " + dse.ask + ", CSE " + cse.ask + ")");
            }
            double best = (dse.ask < cse.ask ? dse : cse).askQty, qty = best + 10;
            if (qty > 500) throw new Blocked("The best ask holds " + fmt(best) + " shares; too many to buy for a test");
            Set<String> before = r.gw.orders(c).keySet();
            r.own(c, r.place(c, "BUY", qty, "Priority", Price.HIGH), who + " priority buy of " + fmt(qty));
            Order moved = waitMoved(r, c, before, "BUY", dse.ask < cse.ask ? "DSE" : "CSE");
            if (r.check(who + " client " + c + ": rest moves on", "new order on the other exchange", moved == null ? "none" : moved.id, moved != null)) {
                r.flag(who + " client " + c + ": new order", c, moved.id, foreign ? "N" : "Y");
            }
        }
    }

    static List<Order> since(Run r, String c, Set<String> before) {
        List<Order> out = new ArrayList<>(r.gw.orders(c).values());
        out.removeIf(o -> before.contains(o.id));
        return out;
    }

    static double filled(List<Order> orders, String ex) {
        return orders.stream().filter(o -> ex.isEmpty() || o.exchange.equals(ex)).mapToDouble(o -> o.filled).sum();
    }

    /** SN-10 only works while DSE has the best bid for fewer than 80 shares, so wait for that moment. */
    static void waitForDseBid(Run r) {
        double minutes = Double.parseDouble(env("SN_WAIT_MIN", "10"));
        String now = "";
        for (int n = 0; n < Math.max(1, (int) (minutes * 30)); n++) {
            r.needsOpen();
            Map<String, Quote> q = r.gw.quotes();
            Quote dse = q.get("DSE"), cse = q.get("CSE");
            if (dse.bid > cse.bid && cse.bid > 0 && dse.bidQty > 0 && dse.bidQty < 80) return;
            now = "DSE bid " + dse.bid + " for " + fmt(dse.bidQty) + ", CSE bid " + cse.bid;
            if (r.gw.live() && n % 15 == 0) System.out.println("  Waiting for DSE to have the best bid, for fewer than 80 shares. Now: " + now);
            r.gw.pause(2);
        }
        throw new Blocked("DSE did not have the best bid for fewer than 80 shares within " + fmt(minutes) + " minutes (" + now + ")");
    }

    static void sn10(Run r) {
        r.needsOpen();
        Quote d = r.gw.quotes().get("DSE"), s = r.gw.quotes().get("CSE");
        if (d.up > 0 && d.up <= s.down) {
            throw new Blocked("DSE can never have the best bid in this symbol today: its highest price is " + d.up + " and the lowest on CSE is " + s.down + ". Use another symbol");
        }
        String c = r.freshNetting("CSE", false);
        if (!r.gw.offersBids(c)) waitForDseBid(r);
        r.gw.buyFill(c, 100, "CSE");
        r.start("Start: 100 bought on CSE", c, "DSE", 100, 200);
        r.mine.addAll(r.gw.offerBids(c));
        waitForDseBid(r);
        Set<String> before = r.gw.orders(c).keySet();
        r.own(c, r.place(c, "SELL", 80, "Priority", Price.HIGH), "Priority sell of 80");
        Order moved = waitMoved(r, c, before, "SELL", "DSE");
        if (moved == null && filled(since(r, c, before), "") >= 80) throw new Blocked("DSE filled all 80, so there was nothing to move");
        if (!r.check("2. Rest moves to CSE", "new CSE sell", moved == null ? "none" : moved.id, moved != null)) return;
        r.flag("2. New CSE sell", c, moved.id, "Y");
        List<Order> now = since(r, c, before);
        for (int i = 0; i < (r.gw.live() ? 60 : 1) && filled(now, "") < 80; i++) {
            r.gw.pause(1);
            now = since(r, c, before);
        }
        if (filled(now, "") != 80) throw new Blocked("The 80 shares did not all fill, so the final numbers do not apply");
        double onDse = filled(now, "DSE");
        r.expect("2. All filled, " + fmt(onDse) + " on DSE", c, "DSE", 100 - onDse, 120);
    }

    static void sn11(Run r) {
        r.needsOpen();
        int done = 0, sellWon = 0, modifyWon = 0;
        for (int n = 1; n <= repeats && !FAIL.equals(r.status()); n++) {
            String c;
            try {
                c = r.clean("", false, true, "");
            } catch (Blocked e) {
                if (done == 0) throw e;
                break;
            }
            Set<String> before = r.gw.orders(c).keySet();
            r.mine.addAll(r.gw.offerBids(c));
            String id = r.sell(c, 10, "DSE");
            Outcome[] o = r.gw.race(c, 80, "Priority", id, 90 + r.extra(c)); // each fits alone, both together do not
            r.track(c, o[0]);
            if (o[0].ok) sellWon++;
            if (o[1].ok) modifyWon++;
            r.gw.pause(3);
            List<Order> sells = since(r, c, before);
            for (Order x : sells) if (x.isOpen()) r.mine.add(List.of(c, x.id));
            double used = sells.stream().mapToDouble(Order::held).sum();
            r.check("Round " + n + ": open plus filled sells", "<= " + fmt(100 + r.extra(c)), fmt(used), used <= 100 + r.extra(c));
            raceChecks(r, c, "Round " + n + ": ");
            for (Order x : sells) if (x.isOpen()) r.gw.cancel(c, x.id);
            done++;
        }
        if (done < repeats && !FAIL.equals(r.status())) {
            r.forced = REVIEW;
            r.addNote(done + " of " + repeats + " rounds ran. Each round can use up 80 shares, so add clients or use one with more.");
        }
        if (sellWon + modifyWon < done && !FAIL.equals(r.status())) r.forced = REVIEW; // a round where neither got through proves nothing
        r.addNote("In " + done + " rounds the new sell got through " + sellWon + " times and the modify " + modifyWon + " times.");
    }

    // --- extra areas ---
    static void exNextDay(Run r) {
        Map<String, String> earlier = new LinkedHashMap<>();
        for (String k : r.setup.state.stringPropertyNames()) {
            if (k.startsWith("traded.") && r.setup.state.getProperty(k).compareTo(today()) < 0) earlier.put(k.substring(7), r.setup.state.getProperty(k));
        }
        if (earlier.isEmpty()) throw new Blocked("No netting trades from an earlier day are recorded. Run this the morning after a live run");
        for (Map.Entry<String, String> e : earlier.entrySet()) {
            String c = e.getKey();
            if (r.gw.orders(c).values().stream().anyMatch(o -> o.filled > 0 || o.isOpen())) throw new Blocked("Client " + c + " already has orders today");
            double[] p = r.gw.saleable(c);
            r.check("Client " + c + ", traded " + e.getValue(), "DSE equals CSE", show(p), p[0] == p[1]);
        }
    }

    static void exCash(Run r) {
        String c = r.bought("DSE");
        double start = r.gw.cash(c);
        r.gw.fill(c, r.sell(c, 50, "DSE", Price.TOUCH, false), 50);
        r.gw.pause(2);
        double sold = r.gw.cash(c);
        r.gw.buyFill(c, 10, "DSE");
        r.gw.pause(2);
        r.steps.add(new Step("Buying power", "follows the exchange rules", String.format(Locale.ROOT,
                "%,.2f, after selling 50 %,.2f, after buying 10 %,.2f", start, sold, r.gw.cash(c)), REVIEW));
        r.note = "The document gives no figures for this rule, so a person must judge the recorded amounts";
    }

    static void exAllowList(Run r) {
        r.needsSettings();
        String listed = r.fresh("", false), unlisted = r.fresh(listed, false);
        r.gw.allowOnly(listed);
        r.gw.buyFill(listed, 100, "DSE");
        r.gw.buyFill(unlisted, 100, "DSE");
        double qty = 200 + r.extra(listed), tooMany = 200 + r.extra(unlisted);
        Outcome o = r.place(listed, "SELL", qty, "DSE", Price.HIGH);
        r.track(listed, o);
        r.must(o, "Listed client " + listed + ": sell " + fmt(qty));
        r.expect("Unlisted client " + unlisted + ": after buying 100", unlisted, "DSE", 100, 100);
        r.trySell("Unlisted client " + unlisted + ": sell " + fmt(tooMany), unlisted, tooMany, "DSE");
    }

    static void exNettingOff(Run r) {
        r.needsSettings();
        String c = r.freshNetting("DSE", false);
        r.gw.setMode("NONE");
        r.gw.buyFill(c, 100, "DSE");
        r.expect("After buying 100", c, "DSE", 100, 100);
        r.trySell("Sell " + fmt(200 + r.extra(c)), c, 200 + r.extra(c), "DSE");
    }

    static void exCseParking(Run r) {
        Properties s = r.setup.state;
        if (today().equals(s.getProperty("EX-06.date"))) {
            if (!r.gw.marketOpen()) throw new Blocked("The CSE sell is parked. Run EX-06 again after the market opens");
            String c = s.getProperty("EX-06.client"), id = s.getProperty("EX-06.order");
            r.mine.add(List.of(c, id));
            String status = r.gw.orders(c).get(id).status, low = status.toLowerCase(Locale.ROOT);
            r.check("Parked sell goes out at the open", "sent", status, !PARKED.contains(low) && !"rejected".equals(low));
            r.cancel(c, id);
            r.expect("After the cancel", c, "DSE", Double.parseDouble(s.getProperty("EX-06.dse")), Double.parseDouble(s.getProperty("EX-06.cse")));
            r.gw.setCseParking(Boolean.parseBoolean(s.getProperty("EX-06.flag")));
            s.keySet().removeIf(k -> k.toString().startsWith("EX-06."));
            return;
        }
        if (r.gw.marketOpen()) throw new Blocked("The CSE sell must be placed before the market opens");
        r.needsSettings();
        String c = r.setup.main, id;
        boolean flag = r.gw.setCseParking(true);
        double[] before;
        try {
            before = r.gw.saleable(c);
            id = r.sell(c, 80, "CSE");
        } catch (RuntimeException e) {
            r.gw.setCseParking(flag);
            throw e;
        }
        r.mine.clear();
        s.setProperty("EX-06.date", today());
        s.setProperty("EX-06.client", c);
        s.setProperty("EX-06.order", id);
        s.setProperty("EX-06.dse", String.valueOf(before[0]));
        s.setProperty("EX-06.cse", String.valueOf(before[1]));
        s.setProperty("EX-06.flag", String.valueOf(flag));
        r.forced = PENDING;
        r.note = "The CSE sell is parked and IS_CSE_PARKING is on. Run EX-06 again after the market opens";
    }

    // =========================================================================
    // 5. CORNER CASES (expected numbers worked out from the document's rules)
    // =========================================================================
    static void cc01(Run r) {
        String c = r.bought("DSE"), a = r.sell(c, 100, "DSE"), b = r.sell(c, 100, "DSE");
        r.expect("Two sells of 100", c, "DSE", 0, 0);
        r.cancel(c, a, "Cancel the first");
        r.expect("After the first cancel", c, "DSE", 100, 100);
        r.cancel(c, b, "Cancel the second");
        r.expect("After both cancels", c, "DSE", 200, 100);
    }

    static void cc02(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 150, "DSE");
        r.cancel(c, id);
        Outcome again = r.gw.cancel(c, id);
        r.check("Cancel the same order again", "no effect", again.reason.isEmpty() ? "accepted, no effect" : again.reason, true);
        r.expect("Shares come back once only", c, "DSE", 200, 100);
    }

    static void cc03(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 80, "DSE");
        r.refused("Modify 80 to " + fmt(201 + r.extra(c)), r.gw.modify(c, id, 201 + r.extra(c)));
        r.expect("Nothing changed", c, "DSE", 120, 100);
        r.cancel(c, id);
        r.expect("After the cancel", c, "DSE", 200, 100);
    }

    static void cc04(Run r) {
        String c = r.bought("DSE");
        r.trySell("Sell " + fmt(201 + r.extra(c)) + ", one too many", c, 201 + r.extra(c), "DSE");
        r.expect("Nothing changed", c, "DSE", 200, 100);
    }

    static void cc05(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 200 + r.extra(c), "DSE");
        r.expectExact("Sell everything on DSE", c, "DSE", 0, 0);
        r.trySell("Sell 1 more on CSE", c, 1, "CSE");
        r.cancel(c, id);
        r.expect("After the cancel", c, "DSE", 200, 100);
    }

    static void cc06(Run r) {
        String c = r.bought("DSE"), a = r.sell(c, 150, "DSE"), b = r.sell(c, 50, "CSE");
        r.expect("150 on DSE and 50 on CSE", c, "DSE", 0, 0);
        r.cancel(c, a, "Cancel the DSE sell");
        r.expect("The CSE sell still holds 50 matured", c, "DSE", 150, 50);
        r.cancel(c, b, "Cancel the CSE sell");
        r.expect("After both cancels", c, "DSE", 200, 100);
    }

    static void cc07(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 80, "DSE", Price.HIGH, true);
        r.expect("Parked sell of 80", c, "DSE", 120, 100);
        r.cancel(c, id, "Cancel without releasing");
        r.expect("After the cancel", c, "DSE", 200, 100);
    }

    static void cc08(Run r) {
        String c = r.bought("DSE"), id = r.own(c, r.place(c, "BUY", 50, "DSE", Price.LOW), "Buy 50 below the market");
        r.expect("An unfilled buy adds nothing", c, "DSE", 200, 100);
        r.cancel(c, id);
        r.expect("After the cancel", c, "DSE", 200, 100);
    }

    static void cc09(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 80, "DSE");
        r.must(r.gw.modify(c, id, 80, Price.HIGH_ALT, false), "Modify the price only");
        r.expect("Quantity unchanged", c, "DSE", 120, 100);
        r.cancel(c, id);
        r.expect("After the cancel", c, "DSE", 200, 100);
    }

    static void cc10(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 80, "DSE", Price.TOUCH, false);
        r.gw.fill(c, id, 50);
        Outcome o = r.gw.modify(c, id, 40);
        r.check("Modify below the filled 50", "refused", o.ok ? "accepted" : "refused: " + o.reason, !o.ok);
        r.expect("Nothing changed", c, "DSE", 120, 100);
        r.cancel(c, id, "Cancel the rest");
        r.expect("After the cancel", c, "DSE", 150, 100);
    }

    static void cc11(Run r) {
        String c = r.bought("DSE"), id = r.sell(c, 80, "DSE");
        for (int[] s : new int[][] {{150, 50, 50}, {60, 140, 100}, {200, 0, 0}, {100, 100, 100}}) {
            r.must(r.gw.modify(c, id, s[0]), "Modify to " + s[0]);
            r.expect("After " + s[0], c, "DSE", s[1], s[2]);
        }
        r.cancel(c, id);
        r.expect("After the cancel", c, "DSE", 200, 100);
    }

    interface Body { void run(Run r); }

    static class Scenario {
        final String id, title;
        final Body body;
        Scenario(String id, String title, Body body) { this.id = id; this.title = title; this.body = body; }
    }

    // In the document's order: the issues, the extra areas, then the corner cases. A client that has traded cannot be used
    // again for SN-02, SN-10, SN-11, EX-01 SN-02, EX-04 and EX-05 on the same day, so a full run needs several clients.
    static final List<Scenario> SCENARIOS = List.of(
            new Scenario("SN-01", "Two sells close together, then one cancelled", r -> sn01(r, "DSE")),
            new Scenario("SN-02", "A buy filled while a sell was waiting", r -> sn02(r, "DSE")),
            new Scenario("SN-03", "Cancelling a sell right after placing it", r -> sn03(r, "DSE")),
            new Scenario("SN-04 A", "Modifying a sell", r -> sn04a(r, "DSE")),
            new Scenario("SN-04 B", "Modifying a partly filled sell", r -> sn04b(r, "DSE")),
            new Scenario("SN-05", "Cancelling after a rejected modify", Scrip_Netting_QA::sn05),
            new Scenario("SN-06", "Two sell requests at the same moment", Scrip_Netting_QA::sn06),
            new Scenario("SN-07", "Foreign clients must not net", Scrip_Netting_QA::sn07),
            new Scenario("SN-08", "Foreign clients' parked orders", Scrip_Netting_QA::sn08),
            new Scenario("SN-09", "Foreign clients' priority buys", Scrip_Netting_QA::sn09),
            new Scenario("SN-10", "A priority sell did not move to the other exchange", Scrip_Netting_QA::sn10),
            new Scenario("SN-11", "A priority sell ignored the client's other open sells", Scrip_Netting_QA::sn11),
            new Scenario("EX-01 SN-01", "Netting on CSE: two sells, one cancelled", r -> sn01(r, "CSE")),
            new Scenario("EX-01 SN-02", "Netting on CSE: buy filled while a sell was waiting", r -> sn02(r, "CSE")),
            new Scenario("EX-01 SN-03", "Netting on CSE: cancel right after placing", r -> sn03(r, "CSE")),
            new Scenario("EX-01 SN-04 A", "Netting on CSE: modifying a sell", r -> sn04a(r, "CSE")),
            new Scenario("EX-01 SN-04 B", "Netting on CSE: modifying a partly filled sell", r -> sn04b(r, "CSE")),
            new Scenario("EX-02", "Next day", Scrip_Netting_QA::exNextDay),
            new Scenario("EX-03", "Cash", Scrip_Netting_QA::exCash),
            new Scenario("EX-04", "Client allow-list", Scrip_Netting_QA::exAllowList),
            new Scenario("EX-05", "Netting off", Scrip_Netting_QA::exNettingOff),
            new Scenario("EX-06", "CSE parked orders", Scrip_Netting_QA::exCseParking),
            new Scenario("CC-01", "Corner: cancel the first of two sells", Scrip_Netting_QA::cc01),
            new Scenario("CC-02", "Corner: cancel the same order twice", Scrip_Netting_QA::cc02),
            new Scenario("CC-03", "Corner: modify above saleable", Scrip_Netting_QA::cc03),
            new Scenario("CC-04", "Corner: sell one share too many", Scrip_Netting_QA::cc04),
            new Scenario("CC-05", "Corner: sell everything, then one more on CSE", Scrip_Netting_QA::cc05),
            new Scenario("CC-06", "Corner: sells on both exchanges share matured shares", Scrip_Netting_QA::cc06),
            new Scenario("CC-07", "Corner: cancel a parked sell without releasing it", Scrip_Netting_QA::cc07),
            new Scenario("CC-08", "Corner: an unfilled buy is not saleable", Scrip_Netting_QA::cc08),
            new Scenario("CC-09", "Corner: modify the price only", Scrip_Netting_QA::cc09),
            new Scenario("CC-10", "Corner: modify below the filled quantity", Scrip_Netting_QA::cc10),
            new Scenario("CC-11", "Corner: several modifies in a row", Scrip_Netting_QA::cc11));
    static final String BEFORE_OPEN = "SN-08,EX-06,EX-02";

    static Run runOne(Gateway gw, Setup setup, Scenario s) {
        Run r = new Run(gw, setup, s.id, s.title);
        try {
            s.body.run(r);
        } catch (Blocked e) {
            r.forced = BLOCKED;
            r.note = e.getMessage();
        } catch (RuntimeException e) { // a script or browser error proves nothing about netting
            r.forced = BLOCKED;
            r.note = "Script error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            r.cleanup();
            if ("EX-04".equals(s.id)) r.addNote("Check by hand that the Clients Day Netting List is back on its earlier choice");
            if ("EX-04".equals(s.id) || "EX-05".equals(s.id)) {
                try {
                    gw.restoreSettings();
                } catch (RuntimeException e) {
                    r.addNote("RMS SETTINGS NOT RESTORED, fix by hand: " + e.getMessage());
                    if (r.forced.isEmpty()) r.forced = REVIEW;
                }
            }
        }
        return r;
    }

    static void printRun(Run r) {
        System.out.printf("%n[%s] %s - %s%n", r.status(), r.sid, r.title);
        for (Step s : r.steps) System.out.printf("   %-6s %-48s expected %-32s got %s%n", s.status, s.name, s.expected, s.actual);
        if (!r.note.isEmpty()) System.out.println("   Note: " + r.note);
    }

    static void printScorecard(List<Run> runs) {
        String line = "+---------------+---------+------------------------------------------------------------------+";
        System.out.printf("%n%s%n| %-13s | %-7s | %-64s |%n%s%n", line, "ID", "Result", "Issue", line);
        for (Run r : runs) System.out.printf("| %-13s | %-7s | %-64s |%n", r.sid, r.status(), r.title);
        System.out.println(line);
        List<String> totals = new ArrayList<>();
        for (String k : List.of(PASS, FAIL, BLOCKED, REVIEW, PENDING)) totals.add(k + ": " + runs.stream().filter(r -> k.equals(r.status())).count());
        System.out.println(String.join(" | ", totals));
    }

    // =========================================================================
    // 6. OFFLINE SELF-TEST
    // =========================================================================
    private static Run simulate(String sid, String... bugs) { return simulate(MATURE, sid, bugs); }

    private static Run simulate(double mature, String sid, String... bugs) {
        Scenario s = SCENARIOS.stream().filter(x -> x.id.equals(sid)).findFirst().orElseThrow();
        SimGateway gw = new SimGateway(bugs);
        gw.mature = mature;
        List<String> fresh = new ArrayList<>();
        for (int i = 1; i < 25; i++) fresh.add("N" + i);
        Setup setup = new Setup("N0", fresh, "F1", true, new Properties());
        if ("SN-08".equals(sid) || "EX-06".equals(sid)) {
            gw.isOpen = false;
            Run first = runOne(gw, setup, s);
            if (!PENDING.equals(first.status())) return first;
            gw.openMarket();
        }
        if ("EX-02".equals(sid)) setup.state.setProperty("traded.N0", "2000-01-01");
        return runOne(gw, setup, s);
    }

    /** Any order of actions: never negative, and cancelling every open sell gives back exactly what was not sold. */
    private static boolean randomWalk(long seed) {
        Random rnd = new Random(seed);
        SimGateway gw = new SimGateway();
        String c = "N0";
        for (int i = 0; i < 400; i++) {
            List<Order> open = new ArrayList<>(gw.orders(c).values());
            open.removeIf(o -> !o.isOpen());
            String ex = rnd.nextBoolean() ? "DSE" : "CSE";
            int qty = 1 + rnd.nextInt(120), action = rnd.nextInt(5);
            double[] before = gw.saleable(c);
            Order o = open.isEmpty() ? null : open.get(rnd.nextInt(open.size()));
            if (action == 0) {
                Outcome p = gw.place(c, "SELL", qty, ex, Price.HIGH, false, false);
                if (p.ok && rnd.nextInt(10) < 3) {
                    gw.cancel(c, p.orderId);
                    if (!Arrays.equals(before, gw.saleable(c))) return false;
                }
            } else if (action == 1) {
                if (rnd.nextInt(10) < 3) gw.buyFill(c, qty, ex);
            } else if (o != null && action == 2) {
                gw.cancel(c, o.id);
            } else if (o != null && action == 3) {
                gw.modify(c, o.id, qty);
            } else if (o != null && o.qty > o.filled) {
                gw.fill(c, o.id, 1 + rnd.nextInt((int) (o.qty - o.filled)));
            }
            double[] now = gw.saleable(c);
            if (Math.min(now[0], now[1]) < 0) return false;
        }
        double owned = MATURE;
        double[] day = {0, 0};
        for (Order o : gw.orders(c).values()) {
            if (o.isOpen()) gw.cancel(c, o.id);
            double signed = "BUY".equals(o.side) ? o.filled : -o.filled;
            owned += signed;
            day["DSE".equals(o.exchange) ? 0 : 1] += signed;
        }
        double[] end = gw.saleable(c);
        double dse = Math.max(0, day[0]), cse = Math.max(0, day[1]);
        return end[0] - dse == end[1] - cse && end[0] + cse == owned;
    }

    public static boolean testScripNettingQaOffline() { return testScripNettingQaOffline(false); }

    public static boolean testScripNettingQaOffline(boolean verbose) {
        System.out.println("\n=== SCRIP NETTING QA: OFFLINE SELF-TEST (simulated broker, not the platform) ===");
        List<String> failures = new ArrayList<>();
        for (int mature : new int[] {MATURE, BIG}) {
            int good = 0;
            for (Scenario s : SCENARIOS) {
                Run r = simulate(mature, s.id);
                boolean ok = r.status().equals("EX-03".equals(s.id) ? REVIEW : PASS);
                if ((verbose && mature == MATURE) || !ok) printRun(r);
                if (ok) good++;
                else failures.add(s.id + " gave " + r.status() + " on correct behaviour with " + mature + " matured shares");
            }
            System.out.printf("  Correct broker : %d/%d scenarios give the expected result with %d matured shares%n", good, SCENARIOS.size(), mature);
        }
        String[][] bugs = {{"SN-01", "SN-01"}, {"SN-02", "SN-02"}, {"SN-03", "SN-03"}, {"SN-04", "SN-04 A"}, {"SN-04", "SN-04 B"}, {"SN-05", "SN-05"},
                {"SN-06", "SN-06"}, {"SN-07", "SN-07"}, {"SN-08", "SN-08"}, {"SN-09", "SN-09"}, {"SN-10", "SN-10"}, {"SN-11", "SN-11"},
                {"SN-01", "EX-01 SN-01"}, {"SN-02", "EX-01 SN-02"}, {"SN-03", "EX-01 SN-03"}, {"SN-04", "EX-01 SN-04 A"}, {"SN-04", "EX-01 SN-04 B"},
                {"SN-01", "CC-01"}, {"SN-03", "CC-02"}, {"SN-04", "CC-11"}};
        int caught = 0, kept = 0;
        for (String[] b : bugs) {
            if (FAIL.equals(simulate(b[1], b[0]).status()) && FAIL.equals(simulate(BIG, b[1], b[0]).status())) caught++;
            else failures.add("bug " + b[0] + " was not caught by " + b[1]);
        }
        System.out.printf("  Broken broker  : %d/%d injected bugs are caught%n", caught, bugs.length);
        for (boolean comes : new boolean[] {true, false}) { // SN-10 waits for the DSE bid, and trades nothing when it never comes
            SimGateway gw = new SimGateway();
            gw.lateBid = comes ? 3 : 1000000;
            String got = runOne(gw, new Setup("N0", List.of("N1"), "", false, new Properties()), pick("10").get(0)).status();
            if (!got.equals(comes ? PASS : BLOCKED) || (!comes && gw.seq > 0)) failures.add("SN-10 gave " + got + " while waiting for the DSE bid");
        }
        List<String> picked = new ArrayList<>();
        for (Scenario s : pick("11,10,4,SN-10")) picked.add(s.id);
        if (!picked.equals(List.of("SN-11", "SN-10", "SN-04 A", "SN-04 B")) || !"EX-01".equals(serials().get(11)) || !"CC-01".equals(serials().get(17))) {
            failures.add("the serial numbers do not pick the right tests");
        }
        for (int seed = 0; seed < 200; seed++) {
            if (randomWalk(seed)) kept++;
            else failures.add("random sequence " + seed + " broke a rule");
        }
        System.out.printf("  Random orders  : %d/200 random sequences keep the rules%n", kept);
        for (String f : failures) System.out.println("  [FAIL] " + f);
        System.out.println("[SCRIP NETTING QA OFFLINE] " + (failures.isEmpty() ? "ALL PASSED" : "FAILED"));
        return failures.isEmpty();
    }

    // =========================================================================
    // 7. LIVE CONSOLE
    // =========================================================================
    static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.trim().isEmpty() ? fallback : v.trim();
    }

    private static Properties loadState() {
        Properties p = new Properties();
        if (Files.exists(STATE_FILE)) {
            try (InputStream in = Files.newInputStream(STATE_FILE)) {
                p.load(in);
            } catch (IOException | IllegalArgumentException e) {
                System.out.println("[SCRIP NETTING QA] Saved state could not be read: " + e.getMessage());
            }
        }
        return p;
    }

    private static void saveState(Properties p) {
        try (OutputStream out = Files.newOutputStream(STATE_FILE)) {
            p.store(out, "Scrip netting QA: orders waiting for the market open, and clients that traded");
        } catch (IOException e) {
            System.out.println("[SCRIP NETTING QA] State was not saved: " + e.getMessage());
        }
    }

    private static String saveCsv(List<Run> runs) {
        Path path = Paths.get("scrip_netting_results_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".csv");
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(path, StandardCharsets.UTF_8))) {
            w.println("\uFEFFID,Issue,Result,Step,Expected,Actual,Step result,Note");
            for (Run r : runs) {
                for (Step s : r.steps.isEmpty() ? List.of(new Step("", "", "", "")) : r.steps) {
                    List<String> cells = new ArrayList<>();
                    for (String v : new String[] {r.sid, r.title, r.status(), s.name, s.expected, s.actual, s.status, r.note}) cells.add("\"" + v.replace("\"", "\"\"") + "\"");
                    w.println(String.join(",", cells));
                }
            }
        } catch (IOException e) {
            return "not saved: " + e.getMessage();
        }
        return path.toAbsolutePath().toString();
    }

    /** Serial 1 is SN-01, 10 is SN-10, 11 is SN-11, then EX-01 (12) to EX-06 and CC-01 (18) to CC-11. */
    static List<String> serials() {
        Set<String> out = new LinkedHashSet<>();
        for (Scenario s : SCENARIOS) out.add(s.id.substring(0, 5));
        return new ArrayList<>(out);
    }

    static void printSerials() {
        System.out.printf("%n  Serial  ID      Test%n");
        int n = 0;
        for (String id : serials()) {
            List<String> titles = new ArrayList<>();
            for (Scenario s : SCENARIOS) if (s.id.startsWith(id)) titles.add(s.title);
            System.out.printf("  %4d    %s   %s%n", ++n, id, String.join(" / ", titles));
        }
    }

    /** "ALL", or a comma list of serial numbers or ids, run in the order typed. SN-04 picks both A and B; EX-01 all CSE repeats. */
    static List<Scenario> pick(String choice) {
        List<String> wanted = split(choice.toUpperCase(Locale.ROOT));
        if (wanted.isEmpty() || wanted.contains("ALL")) return SCENARIOS;
        List<String> numbers = serials();
        Set<Scenario> out = new LinkedHashSet<>();
        for (String w : wanted) {
            int n = w.matches("[0-9]{1,3}") ? Integer.parseInt(w) : 0;
            String id = n > 0 && n <= numbers.size() ? numbers.get(n - 1) : w;
            List<Scenario> found = new ArrayList<>(SCENARIOS);
            found.removeIf(s -> !s.id.equals(id) && !s.id.startsWith(id + " "));
            if (found.isEmpty()) {
                System.out.println("[SCRIP NETTING QA] '" + w + "' is not a serial number or id on the list.");
                return List.of();
            }
            out.addAll(found);
        }
        return new ArrayList<>(out);
    }

    private static List<String> split(String list) {
        List<String> out = new ArrayList<>();
        for (String s : list.split(",")) if (!s.trim().isEmpty()) out.add(s.trim());
        return out;
    }

    static List<Run> runLive(List<Scenario> scenarios, Setup setup, LiveGateway gw) {
        List<Run> runs = new ArrayList<>();
        try {
            for (Scenario s : scenarios) {
                System.out.printf("%n>>> Running %s - %s%n", s.id, s.title);
                Run r = runOne(gw, setup, s);
                printRun(r);
                runs.add(r);
                saveState(setup.state);
            }
            Set<String> clients = new LinkedHashSet<>(setup.fresh);
            clients.add(setup.main);
            for (String c : clients) {
                try {
                    if (gw.orders(c).values().stream().anyMatch(o -> o.filled > 0)) setup.state.setProperty("traded." + c, today());
                } catch (RuntimeException ignored) { }
            }
        } finally {
            saveState(setup.state);
            gw.close();
        }
        printScorecard(runs);
        System.out.println("[RESULTS] " + saveCsv(runs));
        return runs;
    }

    private static String prompt(WebDriver driver, Scanner sc, String text, String fallback) {
        System.out.print(text);
        return Day_Netting.readLineWithIdleWatchdog(driver, sc, fallback, 300);
    }

    public static void main(WebDriver driver, Scanner sc) {
        System.out.println("\n=== 5. SCRIP NETTING QA (SN-01..SN-11, EXTRA AREAS, CORNER CASES) ===");
        System.out.println("  1. Offline self-test, no orders [ENTER=Default]");
        System.out.println("  2. Live: run everything in serial order, SN-01 first");
        System.out.println("  3. Live: choose from the serial list, for example 10,11");
        System.out.println("  4. Live: before-open and next-day checks (SN-08, EX-06, EX-02)");
        System.out.println("  5. Live: Priority sell tests, SN-10 then SN-11");
        System.out.println("  0. Back");
        String ch = prompt(driver, sc, "Enter Choice (0-5, ENTER=1): ", "1");
        if ("0".equals(ch)) return;
        if (driver == null || !Set.of("2", "3", "4", "5").contains(ch)) {
            testScripNettingQaOffline(true);
            return;
        }
        if ("3".equals(ch)) printSerials();
        String ids = "2".equals(ch) ? "ALL" : "4".equals(ch) ? BEFORE_OPEN : "5".equals(ch) ? "SN-10,SN-11"
                : prompt(driver, sc, "Serial numbers, in the order to run them (comma separated): ", "");
        live(driver, sc, ids);
    }

    /** Main menu choice 9: the SN-03 auto test and the two Priority sell tests in one place. */
    public static void autoTests(WebDriver driver, Scanner sc) {
        System.out.println("\n=== 9. SCRIP NETTING AUTO TESTS (REAL orders) ===");
        System.out.println("  1. SN-03: 34649 IDLC, sell 150 and cancel, 20 rounds. Starts at once");
        System.out.println("  2. SN-10: Priority sell of 80, the rest moves to CSE");
        System.out.println("  3. SN-11: Priority sell of 80 and modify 10 to 90 at the same moment, 20 rounds");
        System.out.println("  4. SN-10, then SN-11");
        System.out.println("  0. Back [ENTER=Default]");
        String ch = prompt(driver, sc, "Enter Choice (0-4, ENTER=0): ", "0"); // no answer must not place orders
        switch (ch) {
            case "0" -> { }
            case "1" -> Scrip_Netting_SN03.main(driver, sc);
            case "2" -> live(driver, sc, "SN-10");
            case "3" -> live(driver, sc, "SN-11");
            case "4" -> live(driver, sc, "SN-10,SN-11");
            default -> System.out.println("[SCRIP NETTING] '" + ch + "' is not on the list. No orders were placed.");
        }
    }

    /** Asks for the clients and a YES, then runs the chosen tests with real orders. */
    private static void live(WebDriver driver, Scanner sc, String ids) {
        List<Scenario> chosen = ids.isEmpty() ? List.of() : pick(ids);
        if (chosen.isEmpty()) {
            System.out.println("[SCRIP NETTING QA] No scenario matches that choice.");
            return;
        }
        // The Priority tests need a symbol that can trade higher on DSE than on CSE; IDLC cannot
        boolean pri = chosen.stream().allMatch(s -> Set.of("SN-10", "SN-11").contains(s.id));
        String symbol = prompt(driver, sc, "Symbol (ENTER=" + env("SN_SYMBOL", pri ? "CITYBANK" : "IDLC") + "): ", env("SN_SYMBOL", pri ? "CITYBANK" : "IDLC")).toUpperCase(Locale.ROOT);
        if (!symbol.contains(".")) symbol += ".PUBLIC";
        String client = prompt(driver, sc, "Main client, holding at least 100 shares (ENTER=" + env("SN_CLIENT", pri ? "01007" : "34649") + "): ", env("SN_CLIENT", pri ? "01007" : "34649"));
        if (client.isEmpty()) {
            System.out.println("[SCRIP NETTING QA] A main client is required.");
            return;
        }
        List<String> fresh = split(prompt(driver, sc, "Other clients with at least 100 shares and no trades today, comma separated (ENTER=" + env("SN_FRESH_CLIENTS", pri ? "37315,24922" : "none") + "): ", env("SN_FRESH_CLIENTS", pri ? "37315,24922" : "")));
        String foreign = prompt(driver, sc, "Foreign (type F) client with at least 100 shares: ", env("SN_FOREIGN_CLIENT", ""));
        String buyer = prompt(driver, sc, "Counterparty that buys (ENTER=" + env("SN_COUNTER_BUYER", pri ? "34601" : "00600") + "): ", env("SN_COUNTER_BUYER", pri ? "34601" : "00600"));
        String seller = prompt(driver, sc, "Counterparty that sells (ENTER=" + env("SN_COUNTER_SELLER", pri ? "00508" : "00600") + "): ", env("SN_COUNTER_SELLER", pri ? "00508" : "00600"));
        boolean settings = "1".equals(prompt(driver, sc, "Allow RMS setting changes? They affect everyone on this server (1=YES, ENTER=NO): ", "0"));
        String pwd = settings ? prompt(driver, sc, "RMS password (ENTER=12345): ", "12345") : "12345";
        List<String> order = new ArrayList<>();
        for (Scenario s : chosen) order.add(s.id);
        System.out.printf("%n  Run order: %s%n", String.join(", ", order));
        System.out.printf("[CONFIRM] %d scenario(s) will place, modify and cancel REAL orders on %s%n", chosen.size(), driver.getCurrentUrl());
        System.out.printf("          Symbol %s | clients %s %s | foreign %s | counterparties %s / %s%n", symbol, client, String.join(", ", fresh), foreign, buyer, seller);
        if (!"YES".equals(prompt(driver, sc, "Type YES to start: ", ""))) {
            System.out.println("[SCRIP NETTING QA] Not started. No orders were placed.");
            return;
        }
        if (!OMSweb_Trade.isAlreadyOnTradePage(driver)) {
            OMSweb_Trade.navigateToTradePage(driver, new WebDriverWait(driver, Duration.ofSeconds(10)), true);
        }
        String ready = "return typeof modify_order_window === 'function' && typeof processCancelOrder === 'function';";
        if (!Boolean.TRUE.equals(((JavascriptExecutor) driver).executeScript(ready))) { // the home address can still show the dashboard
            OMSweb_Trade.navigateToTradePage(driver, new WebDriverWait(driver, Duration.ofSeconds(10)), true);
            sleep(3000);
        }
        if (!Boolean.TRUE.equals(((JavascriptExecutor) driver).executeScript(ready))) {
            System.out.println("[SCRIP NETTING QA] The trade page did not open. No orders were placed.");
            return;
        }
        runLive(chosen, new Setup(client, fresh, foreign, settings, loadState()), new LiveGateway(driver, sc, symbol, buyer, seller, pwd));
    }

    public static void main(String[] args) throws InterruptedException {
        if (args.length > 0 && "test".equalsIgnoreCase(args[0])) {
            if (!testScripNettingQaOffline(Arrays.asList(args).contains("-v"))) System.exit(1);
            return;
        }
        Scanner sc = new Scanner(System.in);
        System.out.println("  1. Offline self-test, no browser and no orders [ENTER=Default]");
        System.out.println("  2. Open the browser, log in and show the live menu");
        String ch = prompt(null, sc, "Enter Choice (1-2, ENTER=1): ", "1");
        if (!"2".equals(ch)) {
            if (!testScripNettingQaOffline(true)) System.exit(1);
            return;
        }
        WebDriver driver = OMSwebmain.createDriver();
        driver.get(env("OMS_BASE_URL", "https://devoms.quantbd.com"));
        OMSweb_Login.main(driver, sc);
        main(driver, sc);
        System.out.println("[SCRIP NETTING QA] Finished. The browser stays open.");
    }
}
