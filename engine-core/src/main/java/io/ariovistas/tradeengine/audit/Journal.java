package io.ariovistas.tradeengine.audit;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Json;
import io.ariovistas.tradeengine.core.Manifest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Portable evidence file: JSON Lines. Line 1 is the manifest, every following line one committed
 * batch in sequence order. The service exports this format and the offline auditor reads it.
 */
public record Journal(Manifest manifest, List<Batch> batches) {

    public Journal {
        batches = List.copyOf(batches);
    }

    public String toJsonLines() {
        StringBuilder sb = new StringBuilder();
        sb.append(Canon.json(Canon.map("type", "manifest", "manifest", manifest.toCanon()))).append('\n');
        for (Batch b : batches) sb.append(Canon.json(Canon.map("type", "batch", "batch", b.toCanon()))).append('\n');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static Journal parse(String text) {
        Manifest manifest = null;
        List<Batch> batches = new ArrayList<>();
        int lineNo = 0;
        for (String line : text.split("\n")) {
            lineNo++;
            if (line.isBlank()) continue;
            Map<String, Object> m = Json.parseObject(line.strip());
            Object type = m.get("type");
            if ("manifest".equals(type)) {
                if (manifest != null) throw new IllegalArgumentException("line " + lineNo + ": second manifest");
                manifest = Manifest.fromCanon((Map<String, Object>) m.get("manifest"));
            } else if ("batch".equals(type)) {
                if (manifest == null) throw new IllegalArgumentException("line " + lineNo + ": batch before manifest");
                batches.add(Batch.fromCanon((Map<String, Object>) m.get("batch")));
            } else {
                throw new IllegalArgumentException("line " + lineNo + ": unknown record type");
            }
        }
        if (manifest == null) throw new IllegalArgumentException("journal has no manifest line");
        return new Journal(manifest, batches);
    }
}
