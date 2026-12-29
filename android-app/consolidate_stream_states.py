# Rewrite a GigaAM streaming step graph so its per-layer cache states travel
# as a few grouped tensors (one per distinct shape) instead of dozens of
# separate ones.
#
# Why: on Android 7 (API 24) ART caps the JNI local reference table at 512
# entries per native call. onnxruntime-android's run() wraps every graph
# input and output in a new Java object inside one native call; the step
# graph has 59 inputs + 58 outputs (~117 wrappers) which overflows the table
# and ART aborts with "JNI ERROR (app bug): local reference table overflow
# (max=512)" (see tombstone). Android 8+ has no such cap, so newer devices
# work unchanged.
#
# The rewrite is numerically exact: each member state becomes a Slice of the
# grouped input along axis 0, and the grouped output is a Concat of the
# member outputs. The app (GigaamOnnxRecognizer) treats states positionally
# (shape/dtype come from the manifest), so only the manifest "states" list is
# rewritten alongside the graph; no app code changes are needed.
#
# Usage:
#   python consolidate_stream_states.py --step step.onnx --manifest m.json \
#       --out-step step_c.onnx --out-manifest m_c.json
import argparse
import json
from collections import OrderedDict

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

DATA_IN = {"features", "feature_lengths", "context_frames", "position", "cache_valid"}
DATA_OUT = {"encoded", "encoded_lengths", "next_position", "next_cache_valid"}
DTYPE_NAME = {
    TensorProto.FLOAT: "float32",
    TensorProto.DOUBLE: "float64",
    TensorProto.INT64: "int64",
    TensorProto.INT32: "int32",
    TensorProto.UINT8: "uint8",
    TensorProto.BOOL: "bool",
}


def static_shape(vi):
    dims = []
    for d in vi.type.tensor_type.shape.dim:
        if not d.HasField("dim_value"):
            return None
        dims.append(d.dim_value)
    return tuple(dims)


def make_vi(name, elem_type, shape):
    vi = onnx.ValueInfoProto()
    vi.name = name
    vi.type.tensor_type.elem_type = elem_type
    for s in shape:
        vi.type.tensor_type.shape.dim.add().dim_value = int(s)
    return vi


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--step", required=True)
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--out-step", required=True)
    ap.add_argument("--out-manifest", required=True)
    args = ap.parse_args()

    m = onnx.load(args.step)
    g = m.graph

    state_ins = [vi for vi in g.input if vi.name not in DATA_IN]
    state_outs = [vi for vi in g.output if vi.name not in DATA_OUT]
    assert [vi.name for vi in state_outs] == ["next_" + vi.name for vi in state_ins], \
        "state input/output names are not 1:1 (next_<in>)"
    assert state_ins, "no state inputs found"

    # Group member states by static input shape, in order of first appearance.
    groups = OrderedDict()  # shape tuple -> [member names]
    elem_of = {}
    for vi in state_ins:
        k = static_shape(vi)
        assert k is not None, "state input %s has dynamic shape" % vi.name
        groups.setdefault(k, []).append(vi.name)
        elem_of[k] = vi.type.tensor_type.elem_type

    # Shared Slice index initializers (axes/steps are the same for all slices).
    g.initializer.append(numpy_helper.from_array(np.array([0], np.int64), "consolidate_axes"))
    g.initializer.append(numpy_helper.from_array(np.array([1], np.int64), "consolidate_steps"))

    new_inputs = [vi for vi in g.input if vi.name in DATA_IN]
    slice_nodes = []
    concat_nodes = []
    new_outputs = [vi for vi in g.output if vi.name in DATA_OUT]
    manifest_states = []

    for gi, (k, members) in enumerate(groups.items()):
        n, et = len(members), elem_of[k]
        gshape = [n] + list(k[1:])
        g_in, g_out = "states_%d" % gi, "next_states_%d" % gi
        new_inputs.append(make_vi(g_in, et, gshape))
        new_outputs.append(make_vi(g_out, et, gshape))
        manifest_states.append({"shape": gshape, "dtype": DTYPE_NAME.get(et, "float32")})

        for ki, member in enumerate(members):
            starts = numpy_helper.from_array(
                np.array([ki], np.int64), "%s_start_%s" % (g_in, member))
            ends = numpy_helper.from_array(
                np.array([ki + 1], np.int64), "%s_end_%s" % (g_in, member))
            g.initializer.append(starts)
            g.initializer.append(ends)
            slice_nodes.append(helper.make_node(
                "Slice",
                inputs=[g_in, starts.name, ends.name, "consolidate_axes", "consolidate_steps"],
                outputs=[member],
                name="consolidate_slice_%s" % member))

        concat_nodes.append(helper.make_node(
            "Concat",
            inputs=["next_" + x for x in members],
            outputs=[g_out],
            axis=0,
            name="consolidate_concat_%d" % gi))

    # Slices must precede their consumers, concats may come last.
    orig_nodes = list(g.node)
    del g.node[:]
    g.node.extend(slice_nodes)
    g.node.extend(orig_nodes)
    g.node.extend(concat_nodes)
    del g.input[:]
    g.input.extend(new_inputs)
    del g.output[:]
    g.output.extend(new_outputs)

    onnx.checker.check_model(m)
    onnx.save(m, args.out_step)

    with open(args.manifest, encoding="utf-8") as f:
        man = json.load(f)
    man["states"] = manifest_states
    with open(args.out_manifest, "w", encoding="utf-8") as f:
        json.dump(man, f, ensure_ascii=False, indent=1)

    print("inputs: %d -> %d, outputs: %d -> %d" % (
        len(state_ins) + len(DATA_IN), len(new_inputs),
        len(state_outs) + len(DATA_OUT), len(new_outputs)))
    for gi, (k, members) in enumerate(groups.items()):
        print("  states_%d: %d x %s" % (gi, len(members), list(k)))


if __name__ == "__main__":
    main()
