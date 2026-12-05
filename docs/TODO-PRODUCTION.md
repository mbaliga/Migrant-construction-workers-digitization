
## ml-worker
- [ ] PLACEHOLDER bounding boxes in `ml-worker/templates/ts_form_xxvii.yaml` must be calibrated against real scans of the printed Form XXVII (both pages); add a calibration/overlay tool and per-page deskew/anchor detection
- [ ] Bhashini adapters are SKELETONS: verify the pipeline request/response shapes, auth headers, service ids, language-code mapping, language identification (ASR with no hint raises NotImplementedError), OCR confidence and Telugu transliteration against the live service
- [ ] Real OcrEngine (handwriting Telugu/English) + vision-model second reading and confidence reconciliation; real FactExtractor (LLM) — only a regex mock exists
- [ ] Endpoint guard is lexical: a `.in` domain does not prove India hosting; verify data residency per vendor, and pin egress at the network layer as well
- [ ] Photo and signature zones are not cropped/stored by the worker; add crop upload (needs an api upload contract)
- [ ] Job timeout cannot kill a hung engine thread; move engines to subprocess/async with real cancellation and add a worker concurrency setting
- [ ] Add metrics export (Prometheus) beyond /metrics-lite, and request-id propagation from the api job payload into logs
- [ ] Dockerfile is not built in CI; add an image build + healthcheck smoke test and docker-compose wiring check
