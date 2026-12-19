# Sample data

Everything here is synthetic and was produced by the engine itself, so it is reproducible.

| File | What it is | Made with |
| --- | --- | --- |
| `lab-mixed-seed42.ndjson` | Journal of a `lab` run (3 instruments, 8 accounts): manifest plus 801 sealed batches, 304 trades | `tradeengine-core.jar scenario --profile mixed --seed 42 --commands 800 --fixture lab --journal ...` |
| `lab-mixed-seed42-evidence.zip` | Evidence bundle for the same workload (12 files, checksum manifest) | `tradeengine-core.jar bundle --commands 800 --profile mixed --seed 42 --out ...` |
| `lab-mixed-seed42-report.html` | The HTML report from inside that bundle | `unzip -p ... report.html` |
| `worked-example.ndjson` | The plan's worked example (5 batches) | `tradeengine-core.jar demo --journal ...` |

Try them:

```bash
java -jar engine-core/target/tradeengine-core.jar audit samples/lab-mixed-seed42.ndjson
java -jar engine-core/target/tradeengine-core.jar verify-bundle samples/lab-mixed-seed42-evidence.zip
curl -s -X POST http://127.0.0.1:8074/api/v1/runs/import \
  -H "Authorization: Bearer $TRADEENGINE_ADMIN_TOKEN" -H 'Content-Type: application/x-ndjson' \
  --data-binary @samples/lab-mixed-seed42.ndjson
```

Change any byte of a batch in the journal and both the offline audit and the import refuse it.
