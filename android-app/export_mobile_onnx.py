# Usage: python export_mobile_onnx.py --model v4_rnnt --out android-app/model
# Exports streaming ONNX (frontend/step) + mel filterbank config for the Android app.
import argparse, json, os, sys
from pathlib import Path

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="v4_rnnt")
    ap.add_argument("--out", default="android-app/model")
    ap.add_argument("--future-context-ms", type=int, default=160)
    args = ap.parse_args()
    out = Path(args.out); out.mkdir(parents=True, exist_ok=True)

    # import gigaam from sibling repo if present
    repo = Path(__file__).resolve().parent.parent / "GigaAM"
    if repo.exists():
        sys.path.insert(0, str(repo))
    import torch, numpy as np, gigaam

    # torch >= 2.16 dropped TorchScript (torch.jit.trace/script). The "advance"
    # graph is built with torch.jit inside gigaam and is NOT used by the Android
    # app (it only needs frontend/step/decoder/joint), so skip it gracefully.
    if not hasattr(torch.jit, "trace"):
        import gigaam.utils as _gu

        _gu._export_advance = lambda *a, **k: None
        print("NOTE: torch.jit.trace unavailable -> skipping unused 'advance' export")

    model = gigaam.load_model(args.model, device="cpu")
    stream = gigaam.GigaAMStreaming(model, future_context_ms=args.future_context_ms)
    prefix = stream.to_onnx(str(out), dtype=torch.float32)

    # dump mel config + filterbank for the Android preprocessor
    fe = model.preprocessor.featurizer[0]  # MelSpectrogram
    fb = fe.mel_scale.fb.detach().cpu().numpy()  # (n_freqs, n_mels)
    cfg = {
        "sample_rate": int(model.cfg.preprocessor.sample_rate),
        "n_mels": int(model.cfg.preprocessor.features),
        "n_fft": int(fe.n_fft),
        "win_length": int(fe.win_length),
        "hop_length": int(fe.hop_length),
        "center": bool(model.preprocessor.center),
        "f_min": 0.0,
        "f_max": float(model.cfg.preprocessor.sample_rate) / 2.0,
        "mel_scale": "htk",
        "model_prefix": prefix,
        "future_context_ms": args.future_context_ms,
    }
    (out / "mel_config.json").write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    np.save(out / "mel_filterbank.npy", fb.astype(np.float32))
    # also save as plain json for easy Kotlin loading
    (out / "mel_filterbank.json").write_text(json.dumps(fb.astype(float).tolist()), encoding="utf-8")
    print("Exported to", out)
    print("Files:", sorted(p.name for p in out.iterdir()))

if __name__ == "__main__":
    main()
