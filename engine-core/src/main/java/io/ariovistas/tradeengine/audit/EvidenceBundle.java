package io.ariovistas.tradeengine.audit;

import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Json;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Order;
import io.ariovistas.tradeengine.core.Trade;
import io.ariovistas.tradeengine.core.Batch;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Evidence export for one run (capability C16): a zip with the manifest, the full journal, the
 * independent audit, CSV tables, a readable HTML report and a {@code bundle-manifest.json} listing
 * the SHA-256 of every file. {@link #verify} re-checks every checksum and re-audits the journal
 * offline, so a reviewer needs nothing but the zip and this jar.
 *
 * <p>Bytes are deterministic: entries are written in a fixed order with a fixed timestamp, so the
 * same journal always gives the same zip. Synthetic data only; no tokens or credentials.
 */
public final class EvidenceBundle {
    private EvidenceBundle() {}

    public static final String FORMAT = "tradeengine-evidence-v1";
    private static final long FIXED_TIME = 1_767_225_600_000L; // 2026-01-01T00:00:00Z, keeps zips reproducible

    /** One operator action to include (from the service's audit log). */
    public record Action(String at, String actor, String action, String result) {}

    public static byte[] build(Journal journal, List<Action> actions) {
        Manifest m = journal.manifest();
        Auditor.Report report = Auditor.audit(journal);
        Engine e = new Engine(m);
        for (Batch b : journal.batches()) e.apply(b.parsedCommand());

        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("README.txt", utf8(readme(m, report)));
        files.put("manifest.json", utf8(Canon.json(m.toCanon()) + "\n"));
        files.put("journal.jsonl", utf8(journal.toJsonLines()));
        files.put("audit.json", utf8(Canon.json(report.toView()) + "\n"));
        files.put("trades.csv", utf8(tradesCsv(e)));
        files.put("orders.csv", utf8(ordersCsv(e)));
        files.put("balances.csv", utf8(balancesCsv(e, m)));
        files.put("commands.csv", utf8(commandsCsv(journal)));
        files.put("operator-actions.csv", utf8(actionsCsv(actions == null ? List.of() : actions)));
        files.put("report.html", utf8(Report.html(m, report, e, journal)));

        List<Object> list = new ArrayList<>();
        files.forEach((name, bytes) -> list.add(Canon.map("path", name, "bytes", (long) bytes.length, "sha256", sha(bytes))));
        Map<String, Object> bm = Canon.map("format", FORMAT, "simulationOnly", true, "runId", m.runId(),
                "manifestHash", m.hash(), "ruleVersion", (long) Manifest.RULE_VERSION, "headSeq", report.headSeq(),
                "lastHash", report.lastHash(), "replayDigest", report.replayDigest(), "auditOk", report.ok(), "files", list);
        byte[] bmBytes = utf8(Canon.json(bm) + "\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> f : files.entrySet()) put(zip, f.getKey(), f.getValue());
            put(zip, "bundle-manifest.json", bmBytes);
            put(zip, "bundle-manifest.sha256", utf8(sha(bmBytes) + "  bundle-manifest.json\n"));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return out.toByteArray();
    }

    /** Result of an offline verification. */
    public record Verification(boolean ok, String runId, String headSeq, String replayDigest, int files, List<String> findings) {
        public Map<String, Object> toView() {
            return Canon.map("ok", ok, "runId", runId, "headSeq", headSeq, "replayDigest", replayDigest,
                    "files", (long) files, "findings", new ArrayList<Object>(findings));
        }
    }

    @SuppressWarnings("unchecked")
    public static Verification verify(byte[] zipBytes) {
        List<String> findings = new ArrayList<>();
        Map<String, byte[]> entries = new TreeMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry ze;
            long total = 0;
            while ((ze = zip.getNextEntry()) != null) {
                if (ze.isDirectory() || ze.getName().contains("..") || ze.getName().startsWith("/")) {
                    findings.add("unexpected entry " + ze.getName());
                    continue;
                }
                byte[] data = zip.readNBytes(64 * 1024 * 1024);
                total += data.length;
                if (total > 256L * 1024 * 1024) throw new IOException("bundle too large");
                if (entries.put(ze.getName(), data) != null) findings.add("duplicate entry " + ze.getName());
            }
        } catch (IOException ex) {
            return new Verification(false, null, null, null, 0, List.of("not a readable zip: " + ex.getMessage()));
        }
        byte[] bmBytes = entries.get("bundle-manifest.json");
        byte[] bmSum = entries.get("bundle-manifest.sha256");
        if (bmBytes == null || bmSum == null) {
            return new Verification(false, null, null, null, entries.size(), List.of("bundle-manifest.json or its checksum is missing"));
        }
        if (!new String(bmSum, StandardCharsets.UTF_8).startsWith(sha(bmBytes) + " ")) {
            findings.add("bundle-manifest.json does not match bundle-manifest.sha256");
        }
        Map<String, Object> bm;
        try {
            bm = Json.parseObject(new String(bmBytes, StandardCharsets.UTF_8).strip());
        } catch (RuntimeException ex) {
            return new Verification(false, null, null, null, entries.size(), List.of("bundle manifest is not valid JSON"));
        }
        if (!FORMAT.equals(bm.get("format"))) findings.add("unknown bundle format " + bm.get("format"));
        java.util.Set<String> listed = new java.util.HashSet<>(List.of("bundle-manifest.json", "bundle-manifest.sha256"));
        for (Object o : (List<Object>) bm.get("files")) {
            Map<String, Object> f = (Map<String, Object>) o;
            String path = (String) f.get("path");
            listed.add(path);
            byte[] data = entries.get(path);
            if (data == null) {
                findings.add("missing file " + path);
            } else if (!sha(data).equals(f.get("sha256"))) {
                findings.add("checksum mismatch for " + path);
            }
        }
        for (String name : entries.keySet()) if (!listed.contains(name)) findings.add("unlisted file " + name);

        String digest = null;
        byte[] jbytes = entries.get("journal.jsonl");
        if (jbytes != null) {
            try {
                Journal j = Journal.parse(new String(jbytes, StandardCharsets.UTF_8));
                Auditor.Report r = Auditor.audit(j);
                digest = r.replayDigest();
                if (!r.ok()) r.findings().forEach(x -> findings.add("journal audit: " + x));
                if (!String.valueOf(r.headSeq()).equals(bm.get("headSeq"))) findings.add("head seq differs from the bundle manifest");
                if (!r.lastHash().equals(bm.get("lastHash"))) findings.add("last hash differs from the bundle manifest");
                if (digest == null || !digest.equals(bm.get("replayDigest"))) findings.add("replay digest differs from the bundle manifest");
                if (!j.manifest().hash().equals(bm.get("manifestHash"))) findings.add("manifest hash differs");
            } catch (RuntimeException ex) {
                findings.add("journal could not be read: " + ex.getMessage());
            }
        }
        return new Verification(findings.isEmpty(), (String) bm.get("runId"), (String) bm.get("headSeq"), digest,
                entries.size(), findings);
    }

    // ------------------------------------------------------------------ content

    private static String readme(Manifest m, Auditor.Report r) {
        return """
                TradeEngine evidence bundle (%s)
                SIMULATION ONLY: synthetic instruments and accounts. No real money, orders or market data.

                Run:            %s
                Head sequence:  %d
                Last hash:      %s
                Replay digest:  %s
                Audit:          %s

                Files
                  manifest.json         the run's immutable genesis manifest
                  journal.jsonl         every committed batch, hash-chained to the manifest
                  audit.json            independent BigInteger audit with full re-execution
                  trades.csv            public trade tape (maker/taker order ids, no tokens)
                  orders.csv            every order with its final state
                  balances.csv          final balances rebuilt by re-executing the journal
                  commands.csv          one row per committed command and its outcome
                  operator-actions.csv  operator actions recorded by the service (if any)
                  report.html           readable summary of all of the above
                  bundle-manifest.json  size and SHA-256 of every file above

                Verify offline:
                  java -jar tradeengine-core.jar verify-bundle <this zip>
                """.formatted(FORMAT, m.runId(), r.headSeq(), r.lastHash(), r.replayDigest(), r.ok() ? "OK" : "FINDINGS");
    }

    private static String tradesCsv(Engine e) {
        StringBuilder sb = new StringBuilder("trade_id,seq,symbol,lots,price_ticks,aggressor_side,maker_order_id,taker_order_id\n");
        for (Trade t : e.trades()) {
            row(sb, t.tradeId(), t.seq(), t.symbol(), t.lots(), t.priceTicks(), t.aggressorSide(), t.makerOrderId(), t.takerOrderId());
        }
        return sb.toString();
    }

    private static String ordersCsv(Engine e) {
        StringBuilder sb = new StringBuilder("order_id,account_id,symbol,side,limit_ticks,original_lots,filled_lots,"
                + "remaining_lots,terminated_lots,tif,acceptance_seq,status,reason,replaced_by\n");
        for (Order o : e.allOrders()) {
            row(sb, o.id(), o.accountId(), o.symbol(), o.side(), o.limitTicks(), o.originalLots(), o.filledLots(),
                    o.remainingLots(), o.terminatedLots(), o.tif(), o.acceptanceSeq(), o.status(), o.reason(), o.replacedBy());
        }
        return sb.toString();
    }

    private static String balancesCsv(Engine e, Manifest m) {
        StringBuilder sb = new StringBuilder("account_id,asset,available,reserved\n");
        m.accounts().forEach(a -> {
            row(sb, a.accountId(), "CASH", e.cashAvailable(a.accountId()), e.cashReserved(a.accountId()));
            for (Instrument i : m.instruments()) {
                row(sb, a.accountId(), i.symbol(), e.sharesAvailable(a.accountId(), i.symbol()),
                        e.sharesReserved(a.accountId(), i.symbol()));
            }
        });
        return sb.toString();
    }

    private static String commandsCsv(Journal j) {
        StringBuilder sb = new StringBuilder("seq,type,outcome,reason,events,hash\n");
        for (Batch b : j.batches()) {
            String reason = null;
            for (var ev : b.events()) if (ev.type().endsWith("Rejected")) reason = ev.get("reason");
            Command c = b.parsedCommand();
            row(sb, b.seq(), c.type(), b.outcome(), reason, b.events().size(), b.hash());
        }
        return sb.toString();
    }

    private static String actionsCsv(List<Action> actions) {
        StringBuilder sb = new StringBuilder("at,actor,action,result\n");
        for (Action a : actions) row(sb, a.at(), a.actor(), a.action(), a.result());
        return sb.toString();
    }

    /** CSV row with quoting and spreadsheet formula neutralisation. */
    static void row(StringBuilder sb, Object... cells) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(csv(cells[i] == null ? "" : cells[i].toString()));
        }
        sb.append('\n');
    }

    static String csv(String v) {
        String s = v;
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            s = '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    private static void put(ZipOutputStream zip, String name, byte[] data) throws IOException {
        ZipEntry ze = new ZipEntry(name);
        ze.setTime(FIXED_TIME);
        zip.putNextEntry(ze);
        zip.write(data);
        zip.closeEntry();
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String sha(byte[] data) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
