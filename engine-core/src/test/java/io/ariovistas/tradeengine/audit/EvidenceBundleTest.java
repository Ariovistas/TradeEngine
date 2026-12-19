package io.ariovistas.tradeengine.audit;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceBundleTest {

    static Journal journal(int n) {
        Manifest m = Fixtures.lab("ev-1");
        Engine e = new Engine(m);
        List<Batch> bs = new ArrayList<>();
        for (Command c : ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 3, n, true, 0).commands()) bs.add(e.apply(c));
        return new Journal(m, bs);
    }

    static Map<String, byte[]> unzip(byte[] z) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(z))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) out.put(e.getName(), in.readAllBytes());
        }
        return out;
    }

    static byte[] zip(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bo)) {
            for (var f : files.entrySet()) {
                z.putNextEntry(new ZipEntry(f.getKey()));
                z.write(f.getValue());
                z.closeEntry();
            }
        }
        return bo.toByteArray();
    }

    static byte[] edit(byte[] bundle, String name, UnaryOperator<String> change) throws IOException {
        Map<String, byte[]> files = unzip(bundle);
        files.put(name, change.apply(new String(files.get(name), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        return zip(files);
    }

    @Test
    void freshBundleVerifies() {
        byte[] z = EvidenceBundle.build(journal(500), List.of(new EvidenceBundle.Action("2026-01-01T00:00:00Z", "admin", "export", "ok")));
        EvidenceBundle.Verification v = EvidenceBundle.verify(z);
        assertTrue(v.ok(), () -> v.findings().toString());
        assertEquals("ev-1", v.runId());
        assertEquals("501", v.headSeq());
        assertEquals(12, v.files());
    }

    @Test
    void bundleContainsTheExpectedFiles() throws IOException {
        Map<String, byte[]> files = unzip(EvidenceBundle.build(journal(100), List.of()));
        assertEquals(List.of("README.txt", "manifest.json", "journal.jsonl", "audit.json", "trades.csv", "orders.csv",
                "balances.csv", "commands.csv", "operator-actions.csv", "report.html", "bundle-manifest.json",
                "bundle-manifest.sha256"), new ArrayList<>(files.keySet()));
        String readme = new String(files.get("README.txt"), StandardCharsets.UTF_8);
        assertTrue(readme.contains("SIMULATION"));
    }

    @Test
    void bundleBytesAreDeterministic() {
        Journal j = journal(300);
        assertArrayEquals(EvidenceBundle.build(j, List.of()), EvidenceBundle.build(j, List.of()));
    }

    @Test
    void editedCsvIsDetected() throws IOException {
        byte[] z = edit(EvidenceBundle.build(journal(200), List.of()), "trades.csv", s -> s + "x,y,z\n");
        EvidenceBundle.Verification v = EvidenceBundle.verify(z);
        assertFalse(v.ok());
        assertTrue(v.findings().toString().contains("trades.csv"));
    }

    @Test
    void editedBundleManifestIsDetected() throws IOException {
        byte[] z = edit(EvidenceBundle.build(journal(200), List.of()), "bundle-manifest.json", s -> s.replace("ev-1", "ev-2"));
        assertFalse(EvidenceBundle.verify(z).ok());
    }

    @Test
    void missingFileIsDetected() throws IOException {
        Map<String, byte[]> files = unzip(EvidenceBundle.build(journal(100), List.of()));
        files.remove("orders.csv");
        EvidenceBundle.Verification v = EvidenceBundle.verify(zip(files));
        assertFalse(v.ok());
        assertTrue(v.findings().toString().contains("orders.csv"));
    }

    @Test
    void notAZipIsRejectedCleanly() {
        EvidenceBundle.Verification v = EvidenceBundle.verify("hello".getBytes(StandardCharsets.UTF_8));
        assertFalse(v.ok());
        assertFalse(v.findings().isEmpty());
    }

    @Test
    void csvNeutralisesFormulasAndQuotes() {
        assertEquals("'=SUM(A1)", EvidenceBundle.csv("=SUM(A1)"));
        assertEquals("'+1", EvidenceBundle.csv("+1"));
        assertEquals("'-1", EvidenceBundle.csv("-1"));
        assertEquals("'@x", EvidenceBundle.csv("@x"));
        assertEquals("\"a,b\"", EvidenceBundle.csv("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", EvidenceBundle.csv("say \"hi\""));
        assertEquals("plain", EvidenceBundle.csv("plain"));
        assertEquals("", EvidenceBundle.csv(""));
    }

    @Test
    void operatorActionsAreEscaped() throws IOException {
        byte[] z = EvidenceBundle.build(journal(10), List.of(new EvidenceBundle.Action("t", "=cmd()", "note, with comma", "ok")));
        String csv = new String(unzip(z).get("operator-actions.csv"), StandardCharsets.UTF_8);
        assertTrue(csv.contains("'=cmd()"));
        assertTrue(csv.contains("\"note, with comma\""));
    }

    @Test
    void reportEscapesHtml() {
        assertEquals("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;&amp;&quot;", Report.esc("<script>alert('x')</script>&\""));
        assertEquals("", Report.esc(null));
    }

    @Test
    void reportIsSelfContained() throws IOException {
        String html = new String(unzip(EvidenceBundle.build(journal(400), List.of())).get("report.html"), StandardCharsets.UTF_8);
        assertTrue(html.contains("SIMULATION ONLY"));
        assertTrue(html.contains("<svg"));
        assertFalse(html.contains("<script"));
        assertFalse(html.contains("http://"));
    }
}
