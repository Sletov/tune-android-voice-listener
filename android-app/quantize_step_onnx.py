# Usage: python quantize_step_onnx.py --in <step_fp32.onnx> --out <step_int8.onnx>
# Dynamic int8 quantization of the streaming step model for mobile inference.
#
# Why: the fp32 step model (~950 MB, ~237M params, Conformer) runs with RTF > 1 on
# mid-range phones (e.g. sdm665: ~110-125 ms per 100 ms audio chunk), so the TCP
# backlog grows linearly and recognition latency increases over time. Quantizing
# the MatMul weights (QUInt8, per-channel) cuts the model to ~240 MB and brings
# RTF on sdm665 to ~0.5 with NO drops; the token sequence on test audio is
# identical to fp32 (QInt8 weights were also tested but drifted at token 61/179).
#
# Requires: pip install onnx onnxruntime  (Python 3.10-3.12; built with ort 1.32,
# the resulting Q/DQ graph loads fine on the app's onnxruntime-android 1.20).
# frontend/decoder/joint are tiny (3-5 MB) and are deliberately left in fp32.
import argparse
import os


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True, help="fp32 step ONNX to quantize")
    ap.add_argument("--out", dest="dst", required=True, help="output quantized ONNX")
    args = ap.parse_args()

    from onnxruntime.quantization import quantize_dynamic, QuantType

    size_in = os.path.getsize(args.src)
    quantize_dynamic(
        args.src,
        args.dst,
        op_types_to_quantize=["MatMul"],  # dominant compute; Conv/attention stays fp32
        per_channel=True,
        weight_type=QuantType.QUInt8,
    )
    size_out = os.path.getsize(args.dst)
    print(f"{args.src}: {size_in / 1e6:.0f} MB -> {args.dst}: {size_out / 1e6:.0f} MB "
          f"({size_in / size_out:.1f}x smaller)")


if __name__ == "__main__":
    main()