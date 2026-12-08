#!/usr/bin/env python3
# Generate app/src/main/assets/bpe.vocab for sherpa-onnx hotword support
# from NVIDIA Parakeet TDT v3's HuggingFace tokenizer.json.
#
# v3 switched from SentencePiece (v2) to HF-tokenizers BPE, so sherpa-onnx's
# generate_bpe_vocab.py (which calls sp.get_score()) does not work. We derive
# scores that make ssentencepiece's DP pick the HF-equivalent tokenization.
#
# Format expected by ssentencepiece::LoadVocab: one line per token,
# "token<whitespace>score\n". DP maximizes the sum of scores along a path,
# so we assign a constant negative score per token: the longest tokenization
# wins (fewest segments = largest sum). Ties are broken by rank: tokens that
# came from earlier merges (more frequent) get an epsilon bonus.
#
# Usage:
#   python3 scripts/generate_bpe_vocab.py \
#     --input /tmp/parakeet-tokenizer.json \
#     --output app/src/main/assets/bpe.vocab

import argparse
import json
import math
from pathlib import Path


BASE_COST = -1.0          # per-token cost — longest-match wins
RANK_EPSILON = 1e-4       # tie-break: earlier merges get slightly higher score
BASE_TOKEN_PENALTY = -0.1 # tiny extra penalty for fallback base tokens


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--input", required=True, help="Path to NeMo tokenizer.json")
    ap.add_argument("--output", required=True, help="Path to write bpe.vocab")
    args = ap.parse_args()

    with open(args.input, encoding="utf-8") as f:
        tok = json.load(f)

    model = tok["model"]
    if model.get("type") != "BPE":
        raise SystemExit(f"Expected BPE tokenizer, got {model.get('type')!r}")

    vocab: dict[str, int] = model["vocab"]
    merges: list[list[str]] = model["merges"]

    # For each merge "a b", record the first rank at which its result "a+b" appears.
    token_rank: dict[str, int] = {}
    for rank, pair in enumerate(merges):
        merged = pair[0] + pair[1]
        if merged not in token_rank:
            token_rank[merged] = rank

    out = Path(args.output)
    out.parent.mkdir(parents=True, exist_ok=True)

    n_merge = 0
    n_base = 0
    with out.open("w", encoding="utf-8") as f:
        for token, idx in sorted(vocab.items(), key=lambda kv: kv[1]):
            rank = token_rank.get(token)
            if rank is None:
                score = BASE_COST + BASE_TOKEN_PENALTY
                n_base += 1
            else:
                # Prefer earlier-rank merges on ties by giving them a bonus
                # that shrinks as rank grows. Still strictly less than 0 so
                # the longest-match invariant holds.
                score = BASE_COST + RANK_EPSILON * math.log1p(len(merges) - rank)
                n_merge += 1
            f.write(f"{token}\t{score:.6f}\n")

    print(f"wrote {out} — {n_merge} merge tokens, {n_base} base/special tokens")


if __name__ == "__main__":
    main()
