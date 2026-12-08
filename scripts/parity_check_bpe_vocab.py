#!/usr/bin/env python3
# Compare ssentencepiece's tokenization (what runs on-device via sherpa-onnx)
# against HuggingFace tokenizers (ground truth from nvidia/parakeet-tdt-0.6b-v3).
#
# Divergences in subword splits are OK for hotword boosting — the beam gets
# biased either way. Divergences in base-character fallback are a red flag.
#
# Usage:
#   /tmp/parity-venv/bin/python scripts/parity_check_bpe_vocab.py \
#     --tokenizer-json /tmp/parakeet-tokenizer.json \
#     --bpe-vocab      app/src/main/assets/bpe.vocab

import argparse
from tokenizers import Tokenizer
import ssentencepiece as ssp


# Representative words a user might realistically add as hotwords.
# Mixes English common words, English proper nouns, German city names with
# umlauts (the main EU target), loanwords, and some edge cases.
TEST_WORDS = [
    # English common / neutral
    "hello", "keyboard", "transcription", "offline",
    # English proper nouns
    "Android", "HeliBoard", "WhatsApp", "GitHub",
    # German city names with umlauts
    "Köln", "München", "Düsseldorf", "Zürich", "Nürnberg",
    # German common words
    "Straße", "Fußgänger", "Rüdesheimer", "Schönheit",
    # Loanwords / tech
    "Translander", "Parakeet", "ONNX", "sherpa-onnx",
    # French / Spanish accents (we market EU)
    "café", "naïve", "España", "Andalucía", "Québec",
    # Edge: casing, punctuation, hyphenation
    "e-mail", "U.S.A.", "co-worker",
    # Edge: short, likely tokenized as individual chars
    "a", "I",
    # Edge: numbers mixed
    "COVID19", "iPhone15",
]


def encode_hf(tok: Tokenizer, word: str) -> list[str]:
    # HF ASR tokenizer models usually expect a leading word-start marker; sherpa
    # and ssentencepiece feed hotword strings raw. Match that: encode the raw
    # word. The ▁ prefix will or will not appear depending on normalization.
    enc = tok.encode(word, add_special_tokens=False)
    return enc.tokens


def encode_ssp(sp: ssp.Ssentencepiece, word: str) -> list[str]:
    return sp.Encode(word)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tokenizer-json", required=True)
    ap.add_argument("--bpe-vocab", required=True)
    args = ap.parse_args()

    tok = Tokenizer.from_file(args.tokenizer_json)
    sp = ssp.Ssentencepiece(args.bpe_vocab)

    total = len(TEST_WORDS)
    exact = 0
    divergent: list[tuple[str, list[str], list[str]]] = []

    for word in TEST_WORDS:
        hf = encode_hf(tok, word)
        ss = encode_ssp(sp, word)
        if hf == ss:
            exact += 1
        else:
            divergent.append((word, hf, ss))

    print(f"=== parity check: {exact}/{total} exact match ===\n")
    if divergent:
        print(f"{len(divergent)} divergences:")
        for word, hf, ss in divergent:
            print(f"  {word!r}")
            print(f"    HF   : {hf}")
            print(f"    ssp  : {ss}")
    else:
        print("no divergences.")


if __name__ == "__main__":
    main()
