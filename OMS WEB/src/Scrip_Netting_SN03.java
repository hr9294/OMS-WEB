import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.support.ui.WebDriverWait;

/**
 * SN-03: cancelling a sell right after placing it. Main menu option 9 in OMSwebmain, or run this class directly.
 * It needs no typed input once started.
 *
 * RUNNING THIS CLASS PLACES AND CANCELS REAL ORDERS ON DEVOMS.
 *
 * 1. Buys 100 on DSE for the client (another client sells them), unless today's 100 are already there.
 * 2. Sells 150 on DSE near the highest allowed price, and cancels as soon as the order is accepted. 20 times.
 * 3. Saleable must return to the starting balance after every cancel.
 *
 * It stops at the first unexpected status or balance, cancels its own open orders, and saves a CSV of every step.
 * Orders go through the existing OMSweb_Trade order and cancel code.
 */
public class Scrip_Netting_SN03 {
    static final String URL = "https://devoms.quantbd.com";
    static final String CLIENT = "34649", SELLER = "00600", SYMBOL = "IDLC";
    static final int BUY_QTY = 100, SELL_QTY = 150, ROUNDS = 20;
    static final long ORDER_GAP_MS = 3200; // the platform allows one order per client and side every 3 seconds

    /** Something was not as expected, so no further orders are placed. */
    static class Stop extends RuntimeException {
        private static final long serialVersionUID = 1L;
        Stop(String message) { super(message); }
    }

    interface Site {
        double[] saleable(String client);
        Map<String, Scrip_Netting_QA.Order> orders(String client);
        Scrip_Netting_QA.Quote dse();
        double lastPrice();
        void place(String side, String client, int qty, double rate);
        /** Returns how the order was cancelled. */
        String cancel(String client, String id);
        void cancelById(String client, String id);
        void pause(long ms);
    }

    final Site site;
    final List<String[]> rows = new ArrayList<>();
    final Set<String> before = new HashSet<>();   // orders that were there before this run
    final Set<String> sent = new LinkedHashSet<>(); // client|side|qty of every order this run sent
    int passed;

    Scrip_Netting_SN03(Site site) { this.site = site; }

    // --- recording ---
    void record(String step, String orderId, String expected, String actual, boolean ok) {
        rows.add(new String[] {LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")), step, orderId, expected, actual, ok ? "PASS" : "FAIL"});
        System.out.printf("  %-4s %-30s %-12s expected %-16s got %s%n", ok ? "PASS" : "FAIL", step, orderId, expected, actual);
        if (!ok) throw new Stop(step + ": expected " + expected + ", got " + actual);
    }

    static String show(double[] b) { return Scrip_Netting_QA.fmt(b[0]) + " / " + Scrip_Netting_QA.fmt(b[1]); }

    /** Waits for the balance to settle on the expected value for two reads in a row. */
    void expectBalance(String step, String id, double[] want) {
        double[] got = {-1, -1};
        int hits = 0;
        for (int i = 0; i < 30 && hits < 2; i++) {
            if (i > 0) site.pause(400);
            got = site.saleable(CLIENT);
            hits = got[0] == want[0] && got[1] == want[1] ? hits + 1 : 0;
        }
        record(step, id, show(want), show(got), hits >= 2);
    }

    // --- orders ---
    List<Scrip_Netting_QA.Order> matching(String client, String side, int qty, Set<String> known) {
        List<Scrip_Netting_QA.Order> out = new ArrayList<>();
        for (Scrip_Netting_QA.Order o : site.orders(client).values()) {
            if (!known.contains(o.id) && o.side.equals(side) && o.qty == qty) out.add(o);
        }
        return out;
    }

    /** Places one order and waits until the platform has accepted (or filled) it. */
    Scrip_Netting_QA.Order place(String step, String side, String client, int qty, double rate) {
        Set<String> known = new HashSet<>(site.orders(client).keySet());
        sent.add(client + "|" + side + "|" + qty);
        site.place(side, client, qty, rate);
        Scrip_Netting_QA.Order o = null;
        for (int i = 0; i < 120; i++) {
            List<Scrip_Netting_QA.Order> found = matching(client, side, qty, known);
            if (found.size() > 1) throw new Stop(step + ": one order was sent but " + found.size() + " appeared");
            o = found.isEmpty() ? null : found.get(0);
            if (o != null && Set.of("accepted", "partially filled", "filled", "rejected", "cancelled", "expired").contains(o.status.toLowerCase(Locale.ROOT))) break;
            site.pause(100);
        }
        if (o == null) throw new Stop(step + ": the order never appeared in the order terminal");
        if (!"DSE".equals(o.exchange) || Math.abs(o.price - rate) > 0.001) {
            throw new Stop(step + ": order " + o.id + " went out as " + o.exchange + " at " + o.price + " instead of DSE at " + rate);
        }
        return o;
    }

    Scrip_Netting_QA.Order waitFor(String client, String id, String status) {
        Scrip_Netting_QA.Order o = null;
        for (int i = 0; i < 80; i++) {
            o = site.orders(client).get(id);
            if (o != null && status.equalsIgnoreCase(o.status)) break;
            site.pause(150);
        }
        if (o == null) throw new Stop("Order " + id + " disappeared from the order terminal");
        return o;
    }

    /** A price between the best bid and ask, so our two orders trade with each other. */
    static double privatePrice(Scrip_Netting_QA.Quote q) {
        double low = Math.max(q.bid, q.down), high = q.ask > 0 ? Math.min(q.ask, q.up) : q.up;
        double p = Math.floor((low + high) / 2 * 10 + 1e-6) / 10;
        if (q.up <= 0 || q.down <= 0 || p <= q.bid || p < q.down || p > q.up || (q.ask > 0 && p >= q.ask)) {
            throw new Stop("No free price between bid " + q.bid + " and ask " + q.ask + " for the setup buy");
        }
        return p;
    }

    /** High enough to stay open, and inside both limits: the circuit, and about 10% above the last traded price. */
    static double highPrice(Scrip_Netting_QA.Quote q, double last) {
        if (last <= 0) throw new Stop("The last traded price could not be read");
        double p = Math.min(q.up, Math.floor(last * 1.10 * 10 + 1e-6) / 10 - 0.1);
        p = Math.round(p * 10) / 10.0;
        if (p <= q.bid || p < q.down) throw new Stop("No price above the best bid " + q.bid + " is allowed, so the sell would fill");
        return p;
    }

    void buySetup(double[] start) {
        double free = site.saleable(SELLER)[0];
        if (free < BUY_QTY) throw new Stop("Client " + SELLER + " has only " + Scrip_Netting_QA.fmt(free) + " shares to sell to us");
        double rate = privatePrice(site.dse());
        Scrip_Netting_QA.Order buy = place("Setup buy", "BUY", CLIENT, BUY_QTY, rate);
        if (!"filled".equalsIgnoreCase(buy.status)) {
            if (!"accepted".equalsIgnoreCase(buy.status)) throw new Stop("The setup buy is " + buy.status + " " + buy.remarks);
            Scrip_Netting_QA.Order sell = place("Setup sell", "SELL", SELLER, BUY_QTY, rate);
            String sold = waitFor(SELLER, sell.id, "Filled").status;
            record("Setup: " + SELLER + " sells " + BUY_QTY, sell.id, "Filled", sold, "filled".equalsIgnoreCase(sold));
        }
        String status = waitFor(CLIENT, buy.id, "Filled").status;
        record("Setup: " + CLIENT + " buys " + BUY_QTY, buy.id, "Filled", status, "filled".equalsIgnoreCase(status));
        expectBalance("Setup: balance after the buy", "", new double[] {start[0] + BUY_QTY, start[1]});
    }

    /** Runs the whole test. Returns true only when every round passed and nothing is left open. */
    boolean run() {
        boolean ok = false;
        String reason = "";
        try {
            for (String c : List.of(CLIENT, SELLER)) before.addAll(site.orders(c).keySet());
            if (site.orders(CLIENT).values().stream().anyMatch(Scrip_Netting_QA.Order::isOpen)) {
                throw new Stop("Client " + CLIENT + " already has open " + SYMBOL + " orders. Cancel them first");
            }
            double[] base = site.saleable(CLIENT);
            System.out.println("  Start: client " + CLIENT + " " + SYMBOL + " saleable DSE / CSE = " + show(base));
            if (base[1] < SELL_QTY - BUY_QTY) throw new Stop("Not enough matured shares for a sell of " + SELL_QTY);
            if (base[0] == base[1]) {
                buySetup(base);
                base = new double[] {base[0] + BUY_QTY, base[1]};
            } else if (base[0] - base[1] != BUY_QTY) {
                throw new Stop("DSE must be equal to CSE, or " + BUY_QTY + " above it. It is " + show(base));
            }
            expectBalance("Starting balance", "", base);
            for (int n = 1; n <= ROUNDS; n++) {
                round(n, base);
                passed++;
                if (n < ROUNDS) site.pause(ORDER_GAP_MS);
            }
            ok = true;
        } catch (RuntimeException e) {
            reason = e instanceof Stop ? e.getMessage() : "Script error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        List<String> open = cleanup();
        System.out.printf("%n[SN-03] %s: %d of %d rounds passed%n", ok && open.isEmpty() ? "PASS" : "NOT PASSED", passed, ROUNDS);
        if (!reason.isEmpty()) System.out.println("  Stopped: " + reason);
        System.out.println(open.isEmpty() ? "  No orders from this run are left open." : "  CHECK BY HAND, may still be open: " + String.join(", ", open));
        rows.add(new String[] {"", "Result", "", ROUNDS + " rounds", passed + " rounds. " + reason + (open.isEmpty() ? "" : " Open: " + open), ok && open.isEmpty() ? "PASS" : "FAIL"});
        return ok && open.isEmpty();
    }

    void round(int n, double[] base) {
        Scrip_Netting_QA.Order o = place("Round " + n, "SELL", CLIENT, SELL_QTY, highPrice(site.dse(), site.lastPrice()));
        if (!"accepted".equalsIgnoreCase(o.status)) throw new Stop("Round " + n + ": the sell is " + o.status + " " + o.remarks);
        String how = site.cancel(CLIENT, o.id);
        Scrip_Netting_QA.Order end = waitFor(CLIENT, o.id, "Cancelled");
        record("Round " + n + ": cancel (" + how + ")", o.id, "Cancelled, 0 sold", end.status + ", " + Scrip_Netting_QA.fmt(end.filled) + " sold",
                "cancelled".equalsIgnoreCase(end.status) && end.filled == 0);
        expectBalance("Round " + n + ": balance", o.id, base);
    }

    /** Cancels every open order this run placed. Returns those that could not be confirmed closed. */
    List<String> cleanup() {
        List<String> left = new ArrayList<>();
        if (sent.isEmpty()) return left;
        site.pause(3000); // an order that was slow to appear
        for (String s : sent) {
            String[] p = s.split("\\|");
            try {
                for (Scrip_Netting_QA.Order o : matching(p[0], p[1], Integer.parseInt(p[2]), before)) {
                    if (!o.isOpen()) continue;
                    try {
                        site.cancelById(p[0], o.id);
                    } catch (RuntimeException e) {
                        System.out.println("  Cancel of " + o.id + " failed: " + e.getMessage());
                    }
                    Scrip_Netting_QA.Order now = site.orders(p[0]).get(o.id);
                    if (now == null || now.isOpen()) left.add(p[0] + " " + p[1] + " " + o.id);
                }
            } catch (RuntimeException e) {
                left.add(p[0] + " " + p[1] + " " + p[2] + " (could not be read: " + e.getMessage() + ")");
            }
        }
        return left;
    }

    String save() {
        Path path = Paths.get("scrip_netting_sn03_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".csv");
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(path, StandardCharsets.UTF_8))) {
            w.println("Time,Step,Order id,Expected,Actual,Result");
            for (String[] r : rows) {
                List<String> cells = new ArrayList<>();
                for (String v : r) cells.add("\"" + v.replace("\"", "\"\"") + "\"");
                w.println(String.join(",", cells));
            }
        } catch (IOException e) {
            return "not saved: " + e.getMessage();
        }
        return path.toAbsolutePath().toString();
    }

    // =========================================================================
    // LIVE SITE
    // =========================================================================
    static class Live implements Site {
        /** The portfolio list and the order window must agree, otherwise the balance is still changing. */
        static final String SALEABLE_JS = """
                var client = arguments[0], symbol = arguments[1], done = arguments[2];
                function get(path, args) {
                  return fetch(path + '?' + new URLSearchParams(args), { headers: { 'X-Requested-With': 'XMLHttpRequest' } }).then(function (r) { return r.json(); });
                }
                function one(ex) {
                  return Promise.all([get('/shared/getsaleable/', { clientcode: client, exchange: ex }),
                    get('/shared/checksaleable/', { clientcode: client, symbol: symbol + '.PUBLIC', exchange: ex })]).then(function (r) {
                    var row = [].concat.apply([], r[0]).filter(function (x) { return x && x.symbol === symbol; })[0];
                    return [row ? Number(row.qty) : null, r[1] === null ? null : Number(r[1])];
                  });
                }
                Promise.all([one('DSE'), one('CSE')]).then(function (r) { done([r[0][0], r[1][0], r[0][1], r[1][1]]); }, function (e) { done(String(e)); });
                """;
        /** True when the first terminal row for this client and symbol, the one OMSweb_Trade cancels, is our order. */
        static final String FIRST_ROW_JS = """
                var client = arguments[0], symbol = arguments[1];
                var row = Array.from(document.querySelectorAll('table[id*="market_table"] tbody tr, table.order_terminal_table tbody tr')).filter(function (x) {
                  return x.getAttribute('data-code') === client && (x.getAttribute('data-symbol') || '').indexOf(symbol) !== -1;
                })[0];
                return !!row && row.id === arguments[2] && row.getClientRects().length > 0;
                """;

        final WebDriver driver;
        final WebDriverWait wait;
        final Scrip_Netting_QA.LiveGateway gw;

        Live(WebDriver driver) {
            this.driver = driver;
            this.wait = new WebDriverWait(driver, Duration.ofSeconds(10));
            this.gw = new Scrip_Netting_QA.LiveGateway(driver, null, SYMBOL + ".PUBLIC", "", "", "");
        }

        @Override public double[] saleable(String client) {
            Object r = ((JavascriptExecutor) driver).executeAsyncScript(SALEABLE_JS, client, SYMBOL);
            if (!(r instanceof List)) throw new Stop("Saleable could not be read for " + client + ": " + r);
            List<?> v = (List<?>) r;
            if (v.contains(null)) throw new Stop("Client " + client + " has no readable " + SYMBOL + " position: " + v);
            double[] n = v.stream().mapToDouble(x -> ((Number) x).doubleValue()).toArray();
            return n[0] == n[2] && n[1] == n[3] ? new double[] {n[0], n[1]} : new double[] {-1, -1};
        }

        @Override public Map<String, Scrip_Netting_QA.Order> orders(String client) { return gw.orders(client); }
        @Override public Scrip_Netting_QA.Quote dse() { return gw.quotes().get("DSE"); }

        @Override public double lastPrice() {
            Object r = ((JavascriptExecutor) driver).executeAsyncScript("var done = arguments[1];"
                    + "fetch('/shared/getsymboldata/?mkt_group=PUBLIC&mkt_symbol=' + arguments[0], { headers: { 'X-Requested-With': 'XMLHttpRequest' } })"
                    + ".then(function (x) { return x.json(); }).then(function (d) { done(parseFloat(String(d.ltp).split(',').join('')) || 0); }, function () { done(0); });", SYMBOL);
            return Scrip_Netting_QA.num(r);
        }

        @Override public void place(String side, String client, int qty, double rate) {
            try {
                OMSweb_Trade.placeTradeOrderDirect(driver, wait, side, client, SYMBOL, qty, rate);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Stop("The run was interrupted");
            }
        }

        @Override public String cancel(String client, String id) {
            if (Boolean.TRUE.equals(((JavascriptExecutor) driver).executeScript(FIRST_ROW_JS, client, SYMBOL, id))
                    && OMSweb_Trade.cancelRestingOrderInTerminal(driver, wait, client, SYMBOL)) return "right-click";
            cancelById(client, id);
            return "by order id";
        }

        @Override public void cancelById(String client, String id) {
            Scrip_Netting_QA.Outcome o = gw.cancel(client, id);
            if (!o.ok) throw new Stop("Cancel of order " + id + " was refused: " + o.reason);
        }

        @Override public void pause(long ms) { Scrip_Netting_QA.sleep(ms); }
    }

    /** Runs the test in a browser that is already logged in. Called from the OMSwebmain menu. */
    public static void main(WebDriver driver, Scanner sc) {
        System.out.printf("%n=== SN-03 on %s: client %s, %s, %d rounds of sell %d and cancel ===%n", URL, CLIENT, SYMBOL, ROUNDS, SELL_QTY);
        if (!driver.getCurrentUrl().startsWith(URL)) {
            System.out.println("[SN-03] NOT RUN: the browser is on " + driver.getCurrentUrl() + ". No orders were placed.");
            return;
        }
        OMSweb_Trade.navigateToTradePage(driver, new WebDriverWait(driver, Duration.ofSeconds(10)), false);
        OMSweb_Trade.activeExchange = "DSE";
        Order_Terminal.navigateToOrderTerminal(driver);
        Object ready = ((JavascriptExecutor) driver).executeScript(
                "return typeof cancel_order === 'function' && !!window.jQuery && !!document.querySelector(\"div[title='Place SELL Order']\");");
        if (!Boolean.TRUE.equals(ready)) {
            System.out.println("[SN-03] NOT RUN: the trade page did not open. No orders were placed.");
            return;
        }
        Scrip_Netting_SN03 test = new Scrip_Netting_SN03(new Live(driver));
        test.run();
        System.out.println("[RESULTS] " + test.save());
        System.out.println("[SN-03] Finished. The browser stays open.");
    }

    public static void main(String[] args) throws InterruptedException {
        WebDriver driver = OMSwebmain.createDriver();
        driver.get(URL);
        OMSweb_Login.main(driver, null);
        OMSweb_Trade.navigateToTradePage(driver, new WebDriverWait(driver, Duration.ofSeconds(10)), true);
        OMSweb_Trade.runWidgetColorSelection(driver, null);
        main(driver, null);
    }
}
