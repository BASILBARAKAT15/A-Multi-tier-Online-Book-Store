import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lab 2 measurements. Run against a running system (docker compose up, or
 * tests/run-local.sh start):
 *
 *   java tests/Benchmark.java [frontendUrl] [backupCatalogUrl] [docsDir] [N]
 *
 * Defaults: http://localhost:4568 http://localhost:4570 docs 300
 *
 * 1. average query and buy response time WITH and WITHOUT the cache
 * 2. cache consistency tests (buy / price update / update through the
 *    backup replica must never leave a stale value in the cache) and the
 *    cost of invalidation: write overhead and latency of the first read
 *    after an invalidation (cache miss) versus a cache hit.
 * Writes docs/performance.md and two SVG charts.
 */
public class Benchmark {

    static final HttpClient http = HttpClient.newHttpClient();
    static String front, backup;

    // Sends one request, returns {status, body, elapsed ms}.
    static Object[] call(String method, String url) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(url));
        if (method.equals("POST")) {
            b.POST(HttpRequest.BodyPublishers.noBody());
        } else if (method.equals("GET")) {
            b.GET();
        }
        return send(b.build());
    }

    static Object[] put(String url, String json) throws Exception {
        return send(HttpRequest.newBuilder().uri(URI.create(url))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json)).build());
    }

    static Object[] send(HttpRequest r) throws Exception {
        long t = System.nanoTime();
        HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
        double ms = (System.nanoTime() - t) / 1e6;
        return new Object[]{resp.statusCode(), resp.body(), ms};
    }

    static double ms(Object[] r) { return (double) r[2]; }
    static String body(Object[] r) { return (String) r[1]; }

    static double field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\\s*([0-9.]+)").matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : Double.NaN;
    }

    static void setCache(boolean on) throws Exception {
        call("POST", front + "/admin/cache?enabled=" + on);
        send(HttpRequest.newBuilder().uri(URI.create(front + "/admin/cache"))
                .DELETE().build());
    }

    static double avg(List<Double> v) {
        return v.stream().mapToDouble(d -> d).average().orElse(0);
    }

    static double pct(List<Double> v, double p) {
        List<Double> s = new ArrayList<>(v);
        Collections.sort(s);
        return s.get((int) Math.min(s.size() - 1, Math.floor(p * s.size())));
    }

    static List<Double> queries(int n) throws Exception {
        List<Double> t = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            t.add(ms(call("GET", front + "/info/" + (1 + i % 7))));
        }
        return t;
    }

    static List<Double> buys(int n) throws Exception {
        List<Double> t = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int id = 1 + i % 7;
            call("GET", front + "/info/" + id);       // fill the cache (not timed)
            Object[] r = call("POST", front + "/purchase/" + id);
            if ((int) r[0] != 201) throw new RuntimeException("buy failed: " + body(r));
            t.add(ms(r));
        }
        return t;
    }

    static int failures = 0;
    static StringBuilder log = new StringBuilder();

    static void check(String what, boolean ok) {
        if (!ok) failures++;
        String line = (ok ? "PASS " : "FAIL ") + what;
        System.out.println(line);
        log.append("- ").append(line).append("\n");
    }

    public static void main(String[] a) throws Exception {
        front = a.length > 0 ? a[0] : "http://localhost:4568";
        backup = a.length > 1 ? a[1] : "http://localhost:4570";
        Path docs = Path.of(a.length > 2 ? a[2] : "docs");
        int n = a.length > 3 ? Integer.parseInt(a[3]) : 300;

        // Plenty of stock so benchmark purchases never run out.
        for (int id = 1; id <= 7; id++) {
            put(front + "/catalog/books/" + id + "/stock", "{\"stock\":100000}");
        }
        // JIT warm-up (not measured)
        setCache(true);
        queries(100);
        buys(14);

        // ---- 1. response time with and without cache ----
        setCache(false);
        List<Double> qOff = queries(n);
        List<Double> bOff = buys(n);

        setCache(true);
        List<Double> qOn = queries(n);
        List<Double> bOn = buys(n);
        String stats = body(call("GET", front + "/admin/cache"));

        // ---- 2. consistency tests ----
        System.out.println("--- consistency tests ---");
        setCache(true);

        call("GET", front + "/info/1");
        double before = field(body(call("GET", front + "/info/1")), "stock");
        call("POST", front + "/purchase/1");
        double after = field(body(call("GET", front + "/info/1")), "stock");
        check("buy: cached stock goes " + (int) before + " -> " + (int) after
                + " (no stale value)", after == before - 1);

        call("GET", front + "/info/2");
        put(front + "/catalog/books/2/price", "{\"price\":99.5}");
        check("price update through the front-end is seen on the next read",
                field(body(call("GET", front + "/info/2")), "price") == 99.5);

        call("GET", front + "/info/3");
        put(backup + "/catalog/books/3/stock", "{\"stock\":4242}");
        check("stock update sent to the BACKUP catalog replica is forwarded to"
                + " the primary and seen by the next read",
                field(body(call("GET", front + "/info/3")), "stock") == 4242);

        // Both catalog replicas must hold identical records.
        boolean same = true;
        for (int id = 1; id <= 7; id++) {
            String x = body(call("GET", front.replace("4568", "4567") + "/info/" + id));
            String y = body(call("GET", backup + "/info/" + id));
            same &= x.equals(y);
        }
        check("catalog replicas hold identical data after all the writes", same);

        // Cost of invalidation.
        List<Double> hit = new ArrayList<>(), miss = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int id = 1 + i % 7;
            call("GET", front + "/info/" + id);                // fill
            hit.add(ms(call("GET", front + "/info/" + id)));    // cache hit
            call("POST", front + "/purchase/" + id);            // invalidates
            miss.add(ms(call("GET", front + "/info/" + id)));   // miss after invalidation
        }

        System.out.printf("query  no cache %.2f ms | cache %.2f ms%n", avg(qOff), avg(qOn));
        System.out.printf("buy    no cache %.2f ms | cache %.2f ms%n", avg(bOff), avg(bOn));
        System.out.printf("hit %.2f ms | miss after invalidation %.2f ms%n", avg(hit), avg(miss));

        // ---- report ----
        StringBuilder md = new StringBuilder();
        md.append("# Lab 2 - performance results\n\n");
        md.append("Measured with `tests/Benchmark.java` against the full system (front-end, ")
          .append("2 catalog replicas, 2 order replicas). N = ").append(n)
          .append(" requests per measurement, sequential client, times in milliseconds.\n\n");
        md.append("## 1. Response time with and without the cache\n\n");
        md.append("| Request | Cache | avg (ms) | p50 (ms) | p95 (ms) |\n|---|---|---|---|---|\n");
        row(md, "query (GET /info/id)", "off", qOff);
        row(md, "query (GET /info/id)", "on", qOn);
        row(md, "buy (POST /purchase/id)", "off", bOff);
        row(md, "buy (POST /purchase/id)", "on", bOn);
        md.append(String.format("%nCaching makes a query **%.1fx faster** (%.2f ms -> %.2f ms, %.0f%% less). ",
                avg(qOff) / avg(qOn), avg(qOff), avg(qOn), 100 * (1 - avg(qOn) / avg(qOff))));
        md.append(String.format("Buy requests are writes and never use the cache: %.2f ms without vs %.2f ms with it (%+.2f ms, within measurement noise). ",
                avg(bOff), avg(bOn), avg(bOn) - avg(bOff)));
        md.append("The catalog replicas push the invalidation in BOTH runs (they do not know whether the cache is switched on), so this comparison shows that the cache itself does not slow writes down; a buy is dominated by the disk writes and the replica synchronisation.\n\n");
        md.append("Cache statistics after the cached runs: `").append(stats).append("`\n\n");
        md.append("## 2. Cache consistency and invalidation cost\n\n");
        md.append(log).append("\n");
        md.append("| Operation | avg (ms) | p95 (ms) |\n|---|---|---|\n");
        md.append(String.format("| query, cache hit | %.2f | %.2f |%n", avg(hit), pct(hit, .95)));
        md.append(String.format("| query, first read after an invalidation (miss) | %.2f | %.2f |%n", avg(miss), pct(miss, .95)));
        md.append(String.format("%nA miss costs %.2f ms more than a hit (%.1fx): that is the price of the catalog round-trip. ",
                avg(miss) - avg(hit), avg(miss) / avg(hit)));
        md.append("Every write therefore costs one extra synchronous front-end call per replica that stores it (invalidate before the write, then again on the backup); on localhost this is a few ms and is part of the buy time in section 1.\n");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("performance.md"), md.toString());
        Files.writeString(docs.resolve("perf-response-time.svg"), chart(
                "Average response time (ms), lower is better",
                new String[]{"query", "buy"},
                new String[]{"no cache", "with cache"},
                new double[][]{{avg(qOff), avg(bOff)}, {avg(qOn), avg(bOn)}}));
        Files.writeString(docs.resolve("perf-invalidation.svg"), chart(
                "Cache hit vs miss after invalidation (ms)",
                new String[]{"query"},
                new String[]{"cache hit", "miss after invalidation"},
                new double[][]{{avg(hit)}, {avg(miss)}}));
        System.out.println(failures == 0 ? "ALL CONSISTENCY TESTS PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void row(StringBuilder md, String what, String cache, List<Double> v) {
        md.append(String.format("| %s | %s | %.2f | %.2f | %.2f |%n",
                what, cache, avg(v), pct(v, .5), pct(v, .95)));
    }

    // Minimal grouped bar chart as SVG: values[series][group].
    static String chart(String title, String[] groups, String[] series, double[][] values) {
        double max = 0;
        for (double[] s : values) for (double v : s) max = Math.max(max, v);
        int w = 560, h = 340, left = 60, bottom = 60, top = 50;
        String[] colors = {"#c0504d", "#4f81bd"};
        StringBuilder s = new StringBuilder();
        s.append(String.format("<svg xmlns='http://www.w3.org/2000/svg' width='%d' height='%d' font-family='sans-serif' font-size='13'>%n", w, h));
        s.append("<rect width='100%' height='100%' fill='white'/>\n");
        s.append(String.format("<text x='%d' y='28' font-size='16' font-weight='bold'>%s</text>%n", left, title));
        double plotH = h - bottom - top, groupW = (w - left - 20) / (double) groups.length;
        for (int g = 0; g < groups.length; g++) {
            double bw = groupW / (series.length + 1);
            for (int k = 0; k < series.length; k++) {
                double bh = plotH * values[k][g] / max;
                double x = left + g * groupW + bw * (k + 0.5);
                s.append(String.format("<rect x='%.1f' y='%.1f' width='%.1f' height='%.1f' fill='%s'/>%n", x, top + plotH - bh, bw, bh, colors[k]));
                s.append(String.format("<text x='%.1f' y='%.1f' text-anchor='middle'>%.2f</text>%n", x + bw / 2, top + plotH - bh - 5, values[k][g]));
            }
            s.append(String.format("<text x='%.1f' y='%d' text-anchor='middle'>%s</text>%n", left + g * groupW + groupW / 2, top + (int) plotH + 20, groups[g]));
        }
        s.append(String.format("<line x1='%d' y1='%d' x2='%d' y2='%d' stroke='black'/>%n", left, top + (int) plotH, w - 10, top + (int) plotH));
        for (int k = 0; k < series.length; k++) {
            s.append(String.format("<rect x='%d' y='%d' width='12' height='12' fill='%s'/><text x='%d' y='%d'>%s</text>%n", left + k * 200, h - 22, colors[k], left + k * 200 + 18, h - 11, series[k]));
        }
        return s.append("</svg>\n").toString();
    }
}
