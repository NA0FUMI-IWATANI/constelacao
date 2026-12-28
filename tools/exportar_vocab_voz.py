#!/usr/bin/env python3
"""Exporta só o vocabulário do tokenizer.model do MOSS-TTS-Nano.

O tokenizer.model (SentencePiece BPE, 16.384 peças) tem 471 KB,
metade disso é o precompiled_charsmap do normalizador. O app usa
normalização NFKC própria (MossTokenizer.java, conferida contra o
sentencepiece oficial em pt-BR), então embutimos só as peças
normais em ordem de id (primeira linha = id 271): ~99 KB crus,
~55 KB comprimidos no APK.

Uso: exportar_vocab_voz.py <tokenizer.model> <vocab.txt>
Sem dependências: parse manual do wire format protobuf.
"""
import struct
import sys


def varint(b, i):
    r = s = 0
    while True:
        x = b[i]
        i += 1
        r |= (x & 0x7F) << s
        if not x & 0x80:
            return r, i
        s += 7


def fields(b):
    i = 0
    while i < len(b):
        k, i = varint(b, i)
        f, w = k >> 3, k & 7
        if w == 0:
            v, i = varint(b, i)
        elif w == 2:
            n, i = varint(b, i)
            v, i = b[i:i + n], i + n
        elif w == 5:
            v, i = b[i:i + 4], i + 4
        elif w == 1:
            v, i = b[i:i + 8], i + 8
        else:
            raise ValueError(f"wire type {w}")
        yield f, w, v


def main():
    src, dst = sys.argv[1], sys.argv[2]
    data = open(src, "rb").read()
    pieces = []  # (id, piece, type) — type 1 = NORMAL
    for f, w, v in fields(data):
        if f != 1:
            continue
        piece, typ = "", 1
        for ff, ww, vv in fields(v):
            if ff == 1:
                piece = vv.decode("utf-8")
            elif ff == 3:
                typ = vv
        pieces.append((len(pieces), piece, typ))
    normal = [(i, p) for i, p, t in pieces if t == 1]
    assert normal and normal[0][0] == 271, f"primeira peça normal: {normal[:1]}"
    assert [i for i, _ in normal] == list(range(271, 271 + len(normal))), \
        "peças normais não são contíguas a partir do id 271"
    for _, p in normal:
        assert "\n" not in p and "\r" not in p, repr(p)
    with open(dst, "w", encoding="utf-8") as fh:
        fh.write("\n".join(p for _, p in normal) + "\n")
    print(f"{len(normal)} peças normais (ids 271..{270 + len(normal)}) -> {dst}")


if __name__ == "__main__":
    main()
