#!/usr/bin/env python3
"""Prepara o pacote de voz falada embutido (assets/voz/).

Baixa os modelos ONNX do MOSS-TTS-Nano (Apache-2.0) do Hugging Face
nas versões pinadas por SHA-256, quantiza os pesos para compactar o
APK ao máximo, extrai só a voz Adam + templates do manifesto (sem
presets extras, sem arquivos de clonagem/encode) e exporta o
vocabulário do tokenizador sem o charsmap.

Só entram os 4 grafos que o app usa: prefill, decode_step,
local_fixed_sampled_frame e codec_decode_full. Grafos mortos ficam
fora: local_decoder, local_cached_step, codec encode (clonagem) e
codec decode_step. Prefill e decode_step dividem o mesmo arquivo de
pesos (como no original) — quantizar separado duplicaria ~110 MB.

Quantização (escolhida por experimento em 2026-12-28, frase pt-BR
com a voz Adam, mesma semente; original = 3,76 s de áudio):
- global (prefill/decode): MatMulInteger INT8 por canal +
  embeddings Gather INT8. INT4 aqui quebrou a parada da geração
  (10,0 s de áudio para a mesma frase) — não vale.
- local (quadro de áudio): MatMulInteger INT8 por canal +
  embeddings Gather INT8. INT4 só aqui até gerava (4,16 s), mas
  com RMS bem acima do original e pelo caminho MatMulNBits, que
  nesta CPU gerou ~8x mais lento que o MatMulInteger — não vale
  os ~16 MB economizados.
- codec (decode): DequantizeLinear INT8 por canal (roda uma vez
  por trecho; o custo é desquantizar, não velocidade de quadro).
Pesos que não são MatMul/Conv/Gather (normas, vieses, constantes
de amostragem) ficam em FP32: são poucos MB.

Uso: preparar_voz.py <cache-modelos> <assets-voz>
Requer: python3 com onnx + numpy (só no build; o APK não depende
de Python).
"""
import collections
import hashlib
import json
import os
import sys
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from exportar_vocab_voz import fields as proto_fields  # noqa: E402

HF = "https://huggingface.co/OpenMOSS-Team/{repo}/resolve/main/{name}"
TTS_REPO = "MOSS-TTS-Nano-100M-ONNX"
CODEC_REPO = "MOSS-Audio-Tokenizer-Nano-ONNX"

# nome local -> (repo, sha256 pinado)
ORIGINALS = {
    "moss_tts_prefill.onnx": (TTS_REPO,
        "d56126dcd0574c2f15d98fc6b35eda68d0386b5bd9c5e38e28548d6f2ea8f3db"),
    "moss_tts_decode_step.onnx": (TTS_REPO,
        "698cbc2fc1c2feca16e5895614ed52bbb32ded10f236c076f477b2e69abf32d8"),
    "moss_tts_local_fixed_sampled_frame.onnx": (TTS_REPO,
        "40cdb00efc171c450cf91468e01429caa41b0252222cd308e978f58fe354afa8"),
    "moss_tts_global_shared.data": (TTS_REPO,
        "bce8312c3df6a44545302cae229b61054fe0672e0b252ba59cba47adeed831dc"),
    "moss_tts_local_shared.data": (TTS_REPO,
        "bae7782032c0fb12490ab42afe009f87ae6c75a0f0596fc7b5c08e4d5ee93916"),
    "browser_poc_manifest.json": (TTS_REPO,
        "097d80e993dc29f0bae427590b4f77084a161cb578b50d82c29f455d5faa9eee"),
    "tokenizer.model": (TTS_REPO,
        "c353ee1479b536bf414c1b247f5542b6607fb8ae91320e5af1781fee200fddff"),
    "moss_audio_tokenizer_decode_full.onnx": (CODEC_REPO,
        "0fbbafe3fd4afa2a019af5c5ced204af6e2d1db044fa40f021525d2aee95b4ac"),
    "moss_audio_tokenizer_decode_shared.data": (CODEC_REPO,
        "e69d52e0f4e84ca27850557ee54face46632d3a5a16c89bd246c7c408466dcad"),
}

# grupos de grafos que dividem o mesmo arquivo de pesos:
# (grafos originais, dados originais, dados de saída, grafos de saída, modo)
GROUPS = [
    (["moss_tts_prefill.onnx", "moss_tts_decode_step.onnx"],
     "moss_tts_global_shared.data", "global.data",
     ["prefill.onnx", "decode_step.onnx"], "mmi"),
    (["moss_tts_local_fixed_sampled_frame.onnx"],
     "moss_tts_local_shared.data", "local.data",
     ["local_fixed_sampled_frame.onnx"], "mmi"),
    (["moss_audio_tokenizer_decode_full.onnx"],
     "moss_audio_tokenizer_decode_shared.data", "codec.data",
     ["codec_decode_full.onnx"], "dequant"),
]


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def fetch(cache):
    os.makedirs(cache, exist_ok=True)
    for name, (repo, want) in ORIGINALS.items():
        path = os.path.join(cache, name)
        if os.path.isfile(path) and sha256(path) == want:
            continue
        url = HF.format(repo=repo, name=name)
        print(f"baixando {name} de {repo}…")
        tmp = path + ".tmp"
        urllib.request.urlretrieve(url, tmp)
        got = sha256(tmp)
        if got != want:
            os.remove(tmp)
            raise SystemExit(f"SHA-256 não confere em {name}:\n"
                             f"  esperado {want}\n  obtido   {got}")
        os.rename(tmp, path)


def export_vocab(tokenizer_model, dst):
    data = open(tokenizer_model, "rb").read()
    pieces = []
    for f, w, v in proto_fields(data):
        if f != 1:
            continue
        piece, typ = "", 1
        for ff, ww, vv in proto_fields(v):
            if ff == 1:
                piece = vv.decode("utf-8")
            elif ff == 3:
                typ = vv
        pieces.append((len(pieces), piece, typ))
    normal = [(i, p) for i, p, t in pieces if t == 1]
    assert normal and normal[0][0] == 271
    assert [i for i, _ in normal] == list(range(271, 271 + len(normal)))
    with open(dst, "w", encoding="utf-8") as fh:
        fh.write("\n".join(p for _, p in normal) + "\n")
    return len(normal)


# ---------- quantização com pesos compartilhados ----------

def quantize_group(cache, assets, src_graphs, src_data, out_data,
                   out_graphs, matmul_mode):
    import numpy as np
    import onnx
    from onnx import TensorProto, helper

    def ext_loc(t):
        return {e.key: e.value for e in t.external_data}

    class SharedData:
        def __init__(self, path, location):
            self.f = open(path, "wb")
            self.location = location
            self.offset = 0

        def add(self, name, array):
            raw = array.tobytes()
            pad = (-self.offset) % 64
            if pad:
                self.f.write(b"\0" * pad)
                self.offset += pad
            off = self.offset
            self.f.write(raw)
            self.offset += len(raw)
            dt = {np.dtype(np.float32): TensorProto.FLOAT,
                  np.dtype(np.int8): TensorProto.INT8,
                  np.dtype(np.uint8): TensorProto.UINT8}[array.dtype]
            return dict(name=name, dims=list(array.shape), data_type=dt,
                        offset=off, length=len(raw))

        def proto(self, info):
            t = TensorProto()
            t.name = info["name"]
            t.dims.extend(info["dims"])
            t.data_type = info["data_type"]
            t.data_location = TensorProto.EXTERNAL
            for k, v in [("location", self.location),
                         ("offset", str(info["offset"])),
                         ("length", str(info["length"]))]:
                e = t.external_data.add()
                e.key = k
                e.value = v
            return t

        def close(self):
            self.f.close()

    def consumers(g):
        inits = {t.name for t in g.initializer}
        cons = collections.defaultdict(list)
        for n in g.node:
            for i, inp in enumerate(n.input):
                if inp in inits:
                    cons[inp].append((n.op_type, i))
        return cons

    def qpc(w, axis):
        axes = tuple(i for i in range(w.ndim) if i != axis)
        scale = np.maximum(np.max(np.abs(w), axis=axes) / 127.0,
                           1e-12).astype(np.float32)
        shape = [1] * w.ndim
        shape[axis] = w.shape[axis]
        return (np.clip(np.round(w / scale.reshape(shape)), -127, 127)
                .astype(np.int8), scale)

    models = [onnx.load(os.path.join(cache, p), load_external_data=False)
              for p in src_graphs]
    graphs = [m.graph for m in models]
    mm = np.memmap(os.path.join(cache, src_data), dtype=np.uint8, mode="r")
    sd = SharedData(os.path.join(assets, out_data), out_data)
    cons0 = consumers(graphs[0])
    canon = {}
    for t in graphs[0].initializer:
        loc = ext_loc(t)
        key = (int(loc["offset"]), int(loc["length"]))
        dims = list(t.dims)
        w = (np.frombuffer(mm[key[0]:key[0] + key[1]], dtype=np.float32)
             .reshape(dims).copy()
             if t.data_type == TensorProto.FLOAT else None)
        ops = set(cons0.get(t.name, []))
        base = t.name.replace("onnx::", "w_").replace("/", "_")
        if (w is not None and ops and ops <= {("MatMul", 1), ("Identity", 0)}
                and ("MatMul", 1) in ops and w.ndim == 2
                and matmul_mode != "dequant"):
            if matmul_mode == "nbits4":
                K, N = w.shape
                block = 128
                assert K % block == 0, (K, N)
                wn = w.T.reshape(N, K // block, block)
                sc = np.maximum(np.max(np.abs(wn), axis=2) / 7.0,
                                1e-12).astype(np.float32)
                qq = np.clip(np.round(wn / sc[:, :, None]), -8, 7) \
                    .astype(np.int32) + 8
                packed = (qq[:, :, 0::2] | (qq[:, :, 1::2] << 4)) \
                    .astype(np.uint8)
                canon[key] = dict(role="nbits4", K=int(K), N=int(N),
                                  q=sd.add(base + "_q4", packed),
                                  scale=sd.add(base + "_q4_scale", sc))
            else:  # mmi: MatMulInteger INT8 por canal de saída
                q, s = qpc(w, 1)
                canon[key] = dict(role="mmi", axis=1,
                                  q=sd.add(base + "_q8", q),
                                  scale=sd.add(base + "_q8_scale", s))
        elif w is not None and ops == {("Conv", 1)} and w.ndim >= 2:
            q, s = qpc(w, 0)
            canon[key] = dict(role="dequant", axis=0,
                              q=sd.add(base + "_q8", q),
                              scale=sd.add(base + "_q8_scale", s))
        elif (w is not None and ops == {("Gather", 0)} and w.ndim == 2
              and matmul_mode != "dequant"):
            q, s = qpc(w, 0)
            canon[key] = dict(role="gather",
                              q=sd.add(base + "_q8", q),
                              scale=sd.add(base + "_q8_scale", s.reshape(-1, 1)))
        elif (w is not None and matmul_mode == "dequant" and w.ndim == 2
              and ops and ops <= {("MatMul", 1), ("Identity", 0)}
              and ("MatMul", 1) in ops):
            q, s = qpc(w, 1)
            canon[key] = dict(role="dequant", axis=1,
                              q=sd.add(base + "_q8", q),
                              scale=sd.add(base + "_q8_scale", s))
        else:
            info = sd.add(base, np.frombuffer(
                bytes(mm[key[0]:key[0] + key[1]]), dtype=np.uint8).copy())
            info["dims"] = dims
            info["data_type"] = t.data_type
            canon[key] = dict(role="keep", fp32=info)
    zp_info = sd.add("w_zp_i8", np.zeros((), dtype=np.int8))
    sd.close()

    for model, g, out_name in zip(models, graphs, out_graphs):
        name_map = {}
        new_inits = []
        added = set()
        pre = []
        for t in g.initializer:
            loc = ext_loc(t)
            entry = canon[(int(loc["offset"]), int(loc["length"]))]
            name_map[t.name] = entry
            for info in [entry.get("q"), entry.get("scale"), entry.get("fp32")]:
                if info and info["name"] not in added:
                    added.add(info["name"])
                    new_inits.append(sd.proto(info))
            if entry["role"] == "dequant":
                pre.append(helper.make_node(
                    "DequantizeLinear",
                    [entry["q"]["name"], entry["scale"]["name"]], [t.name],
                    name=t.name + "_dequant", axis=entry["axis"]))
            elif entry["role"] == "keep" and entry["fp32"]["name"] != t.name:
                pre.append(helper.make_node(
                    "Identity", [entry["fp32"]["name"]], [t.name],
                    name=t.name + "_id"))
        if matmul_mode == "mmi" and zp_info["name"] not in added:
            new_inits.append(sd.proto(zp_info))
        id_map = {n.output[0]: n.input[0] for n in g.node
                  if n.op_type == "Identity" and n.input[0] in name_map}
        new_nodes = []
        for idx, n in enumerate(g.node):
            wname = None
            if n.op_type == "MatMul" and len(n.input) >= 2:
                cand = n.input[1]
                if cand in name_map and name_map[cand]["role"] in ("mmi", "nbits4"):
                    wname = cand
                elif (cand in id_map
                      and name_map[id_map[cand]]["role"] in ("mmi", "nbits4")):
                    wname = id_map[cand]
            if wname and name_map[wname]["role"] == "nbits4":
                e = name_map[wname]
                out = n.output[0]
                new_nodes.append(helper.make_node(
                    "MatMulNBits", [n.input[0], e["q"]["name"],
                                    e["scale"]["name"]], [out],
                    name=f"{out}_nbits{idx}", domain="com.microsoft",
                    K=e["K"], N=e["N"], bits=4, block_size=128))
            elif wname:
                e = name_map[wname]
                out = n.output[0]
                p = f"{out}_mmi{idx}"
                new_nodes.append(helper.make_node(
                    "DynamicQuantizeLinear", [n.input[0]],
                    [p + "_aq", p + "_as", p + "_azp"], name=p + "_dql"))
                new_nodes.append(helper.make_node(
                    "MatMulInteger",
                    [p + "_aq", e["q"]["name"], p + "_azp", zp_info["name"]],
                    [p + "_i32"], name=p + "_mm"))
                new_nodes.append(helper.make_node(
                    "Cast", [p + "_i32"], [p + "_f"], name=p + "_cast",
                    to=TensorProto.FLOAT))
                new_nodes.append(helper.make_node(
                    "Mul", [p + "_f", e["scale"]["name"]], [p + "_ws"],
                    name=p + "_mulw"))
                new_nodes.append(helper.make_node(
                    "Mul", [p + "_ws", p + "_as"], [out], name=p + "_mula"))
            elif (n.op_type == "Gather" and n.input
                  and n.input[0] in name_map
                  and name_map[n.input[0]]["role"] == "gather"):
                e = name_map[n.input[0]]
                out = n.output[0]
                p = f"{out}_q8g{idx}"
                gn = onnx.NodeProto()
                gn.CopyFrom(n)
                gn.input[0] = e["q"]["name"]
                gn.output[0] = p + "_raw"
                new_nodes.append(gn)
                new_nodes.append(helper.make_node(
                    "Cast", [p + "_raw"], [p + "_f"], name=p + "_cast",
                    to=TensorProto.FLOAT))
                new_nodes.append(helper.make_node(
                    "Gather", [e["scale"]["name"], n.input[1]], [p + "_s"],
                    name=p + "_gscale", axis=0))
                new_nodes.append(helper.make_node(
                    "Mul", [p + "_f", p + "_s"], [out], name=p + "_mul"))
            elif (n.op_type == "Identity" and n.input[0] in name_map
                  and name_map[n.input[0]]["role"] in ("mmi", "nbits4")):
                pass  # peso agora é consumido direto pelos nós novos
            else:
                new_nodes.append(n)
        if matmul_mode == "nbits4" and not any(
                o.domain == "com.microsoft" for o in model.opset_import):
            model.opset_import.append(helper.make_opsetid("com.microsoft", 1))
        del g.initializer[:]
        g.initializer.extend(new_inits)
        del g.node[:]
        g.node.extend(pre + new_nodes)
        onnx.save_model(model, os.path.join(assets, out_name))


def main():
    cache, assets = sys.argv[1], sys.argv[2]
    fetch(cache)
    os.makedirs(assets, exist_ok=True)
    for old in os.listdir(assets):
        os.remove(os.path.join(assets, old))

    manifest = json.load(open(os.path.join(cache, "browser_poc_manifest.json")))
    adam = next(v for v in manifest["builtin_voices"] if v["voice"] == "Adam")
    templates = manifest["prompt_templates"]

    total_original = 0
    for src_graphs, src_data, out_data, out_graphs, mode in GROUPS:
        for name in src_graphs + [src_data]:
            total_original += os.path.getsize(os.path.join(cache, name))
        quantize_group(cache, assets, src_graphs, src_data, out_data,
                       out_graphs, mode)

    n_pieces = export_vocab(os.path.join(cache, "tokenizer.model"),
                            os.path.join(assets, "vocab.txt"))

    files = []
    for name in sorted(os.listdir(assets)):
        if name == "voz.json":
            continue
        files.append({"nome": name,
                      "tamanho": os.path.getsize(os.path.join(assets, name))})
    pacote = hashlib.sha256(
        json.dumps(files, sort_keys=True).encode()).hexdigest()[:12]
    meta = {
        "pacote": pacote,
        "voz": "Adam",
        "modelo": "MOSS-TTS-Nano (Apache-2.0), quantizado",
        "arquivos": [f for f in files if f["nome"] != "vocab.txt"],
        "user_prefix": templates["user_prompt_prefix_token_ids"],
        "after_reference": templates["user_prompt_after_reference_token_ids"],
        "assistant_prefix": templates["assistant_prompt_prefix_token_ids"],
        "adam_codes": adam["prompt_audio_codes"],
    }
    with open(os.path.join(assets, "voz.json"), "w", encoding="utf-8") as fh:
        json.dump(meta, fh, ensure_ascii=False, separators=(",", ":"))

    total = sum(os.path.getsize(os.path.join(assets, n))
                for n in os.listdir(assets))
    print(f"vocabulário: {n_pieces} peças")
    print(f"originais necessários: {total_original / 1e6:.1f} MB")
    for name in sorted(os.listdir(assets)):
        print(f"  {name}: {os.path.getsize(os.path.join(assets, name)) / 1e6:.2f} MB")
    print(f"pacote de voz no APK (sem compressão): {total / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
