package io.ariovistas.tradeengine.audit;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Trade;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Self-contained HTML audit report (no scripts, no external assets). Every value is escaped. */
final class Report {
    private Report() {}

    static String html(Manifest m, Auditor.Report r, Engine e, Journal j) {
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("""
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>TradeEngine audit report</title>
                <style>
                body{font:14px/1.5 system-ui,-apple-system,Segoe UI,sans-serif;margin:0;background:#0d1117;color:#e6edf3}
                main{max-width:1080px;margin:0 auto;padding:24px}
                h1{font-size:22px;margin:0 0 4px} h2{font-size:16px;margin:28px 0 8px;color:#9fb3c8}
                .badge{display:inline-block;padding:2px 8px;border-radius:4px;font-weight:600;font-size:12px}
                .sim{background:#3b2f00;color:#ffd866;border:1px solid #806600}
                .ok{background:#0f3d24;color:#56d364} .bad{background:#4c1414;color:#ff7b72}
                table{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums}
                th,td{padding:4px 8px;border-bottom:1px solid #263040;text-align:left}
                th{color:#9fb3c8;font-weight:600} td.n{text-align:right}
                code{font:12px ui-monospace,Menlo,Consolas,monospace;color:#a5d6ff;word-break:break-all}
                .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px}
                .card{background:#161b22;border:1px solid #263040;border-radius:8px;padding:12px}
                .card b{display:block;font-size:20px}
                svg{background:#161b22;border:1px solid #263040;border-radius:8px}
                </style></head><body><main>
                """);
        sb.append("<p><span class=\"badge sim\">SIMULATION ONLY</span> synthetic instruments and accounts, no real money</p>");
        sb.append("<h1>Audit report: run ").append(esc(m.runId())).append("</h1>");
        sb.append("<p>Audit result: <span class=\"badge ").append(r.ok() ? "ok\">OK" : "bad\">FINDINGS").append("</span></p>");
        sb.append("<div class=\"grid\">");
        card(sb, "Commands", r.commands());
        card(sb, "Accepted", r.accepted());
        card(sb, "Rejected", r.rejected());
        card(sb, "Trades", r.trades());
        card(sb, "Open orders", e.openOrderCount());
        sb.append("</div>");

        sb.append("<h2>Integrity</h2><table>");
        kv(sb, "Manifest hash", m.hash());
        kv(sb, "Head sequence", String.valueOf(r.headSeq()));
        kv(sb, "Last batch hash", r.lastHash());
        kv(sb, "Replay digest", r.replayDigest());
        kv(sb, "Rule version", String.valueOf(Manifest.RULE_VERSION));
        sb.append("</table>");

        sb.append("<h2>Conservation (BigInteger, from ledger deltas only)</h2><table><tr><th>Asset</th><th>Genesis</th><th>Now</th><th>Equal</th></tr>");
        for (Map.Entry<String, String> g : r.genesisTotals().entrySet()) {
            String now = r.totals().getOrDefault(g.getKey(), "0");
            sb.append("<tr><td>").append(esc(g.getKey())).append("</td><td class=n>").append(esc(g.getValue()))
                    .append("</td><td class=n>").append(esc(now)).append("</td><td>").append(now.equals(g.getValue()) ? "yes" : "NO")
                    .append("</td></tr>");
        }
        sb.append("</table>");

        if (!r.findings().isEmpty()) {
            sb.append("<h2>Findings</h2><ul>");
            for (String f : r.findings()) sb.append("<li>").append(esc(f)).append("</li>");
            sb.append("</ul>");
        }

        sb.append("<h2>Final balances</h2><table><tr><th>Account</th><th>Asset</th><th>Available</th><th>Reserved</th></tr>");
        m.accounts().forEach(a -> {
            balanceRow(sb, a.accountId(), "CASH", e.cashAvailable(a.accountId()), e.cashReserved(a.accountId()));
            for (Instrument i : m.instruments()) {
                balanceRow(sb, a.accountId(), i.symbol(), e.sharesAvailable(a.accountId(), i.symbol()),
                        e.sharesReserved(a.accountId(), i.symbol()));
            }
        });
        sb.append("</table>");

        sb.append("<h2>Trade prices by sequence</h2>");
        for (Instrument i : m.instruments()) chart(sb, i.symbol(), e.trades());

        Map<String, Integer> reasons = new TreeMap<>();
        for (Batch b : j.batches()) {
            for (var ev : b.events()) if (ev.type().endsWith("Rejected")) reasons.merge(ev.get("reason"), 1, Integer::sum);
        }
        if (!reasons.isEmpty()) {
            sb.append("<h2>Rejections by reason</h2><table><tr><th>Reason</th><th>Count</th></tr>");
            reasons.forEach((k, v) -> sb.append("<tr><td>").append(esc(k)).append("</td><td class=n>").append(v).append("</td></tr>"));
            sb.append("</table>");
        }

        List<Trade> trades = e.trades();
        sb.append("<h2>Latest trades</h2><table><tr><th>Trade</th><th>Seq</th><th>Symbol</th><th>Lots</th><th>Price (ticks)</th><th>Aggressor</th></tr>");
        for (int i = trades.size() - 1, n = 0; i >= 0 && n < 100; i--, n++) {
            Trade t = trades.get(i);
            sb.append("<tr><td><code>").append(esc(t.tradeId())).append("</code></td><td class=n>").append(t.seq())
                    .append("</td><td>").append(esc(t.symbol())).append("</td><td class=n>").append(t.lots())
                    .append("</td><td class=n>").append(t.priceTicks()).append("</td><td>").append(t.aggressorSide()).append("</td></tr>");
        }
        sb.append("</table>");
        sb.append("<p style=\"color:#7d8590;margin-top:32px\">Generated by TradeEngine from the committed journal. Hashes detect"
                + " accidental corruption; they do not prove that nobody with database access rewrote the whole chain.</p>");
        sb.append("</main></body></html>\n");
        return sb.toString();
    }

    private static void chart(StringBuilder sb, String symbol, List<Trade> all) {
        List<Trade> ts = new ArrayList<>();
        for (Trade t : all) if (t.symbol().equals(symbol)) ts.add(t);
        sb.append("<h3 style=\"font-size:14px;margin:12px 0 4px\">").append(esc(symbol)).append(" (")
                .append(ts.size()).append(" trades)</h3>");
        if (ts.size() < 2) {
            sb.append("<p>Not enough trades to draw.</p>");
            return;
        }
        int step = Math.max(1, ts.size() / 400);
        long lo = Long.MAX_VALUE;
        long hi = Long.MIN_VALUE;
        for (Trade t : ts) {
            lo = Math.min(lo, t.priceTicks());
            hi = Math.max(hi, t.priceTicks());
        }
        if (hi == lo) hi = lo + 1;
        int w = 1000;
        int h = 160;
        StringBuilder pts = new StringBuilder();
        for (int i = 0; i < ts.size(); i += step) {
            double x = 40 + (w - 60) * (i / (double) (ts.size() - 1));
            double y = 10 + (h - 30) * (1 - (ts.get(i).priceTicks() - lo) / (double) (hi - lo));
            pts.append(String.format(java.util.Locale.ROOT, "%.1f,%.1f ", x, y));
        }
        sb.append("<svg viewBox=\"0 0 ").append(w).append(' ').append(h).append("\" width=\"100%\" role=\"img\" aria-label=\"")
                .append(esc(symbol)).append(" trade prices\"><text x=\"4\" y=\"16\" fill=\"#9fb3c8\" font-size=\"11\">").append(hi)
                .append("</text><text x=\"4\" y=\"").append(h - 14).append("\" fill=\"#9fb3c8\" font-size=\"11\">").append(lo)
                .append("</text><polyline fill=\"none\" stroke=\"#58a6ff\" stroke-width=\"1.5\" points=\"").append(pts)
                .append("\"/></svg>");
    }

    private static void card(StringBuilder sb, String label, long v) {
        sb.append("<div class=\"card\">").append(esc(label)).append("<b>").append(v).append("</b></div>");
    }

    private static void kv(StringBuilder sb, String k, String v) {
        sb.append("<tr><th>").append(esc(k)).append("</th><td><code>").append(esc(v)).append("</code></td></tr>");
    }

    private static void balanceRow(StringBuilder sb, String acct, String asset, long avail, long res) {
        sb.append("<tr><td>").append(esc(acct)).append("</td><td>").append(esc(asset)).append("</td><td class=n>").append(avail)
                .append("</td><td class=n>").append(res).append("</td></tr>");
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
