"""Offline, deterministic K02 parameter search. Only the dev split is read."""

import base64
import hashlib
import itertools
import json
import math
import re
import struct
from pathlib import Path
from typing import NamedTuple


ROOT = Path(__file__).resolve().parents[3]
DATA = ROOT / "src/test/resources/k02/dev"
OUTPUT = ROOT / "target/k02-tuning.json"


class Policy(NamedTuple):
    distance: float
    min_coverage: float
    offset: int
    vector_weight: float
    scale_lexical: bool


LEGACY = Policy(0.72, 0, 60, 1, False)
GRID = (
    (0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65, 0.72),
    (0, 0.10, 0.20, 0.40),
    (1, 4, 12, 60),
    (0.5, 1, 1.5, 2),
    (False, True),
)


def terms(text):
    # Same word boundaries as Passages.terms for the characters in this corpus.
    result = set()
    for word in re.findall(r"[a-z0-9][a-z0-9_]*|[\u4e00-\u9fff]+", text.lower()):
        if word.isascii() or len(word) == 1:
            result.add(word)
        else:
            result.update(word[i:i+2] for i in range(len(word)-1))
    return result


def rows(filename):
    return [line.split("\t") for line in (DATA / filename).read_text(encoding="utf-8").splitlines()]


def candidates():
    passages = dict(rows("passages.tsv"))
    questions = rows("questions.tsv")
    texts = {**passages, **{qid: text for qid, _, _, text in questions}}
    if len(passages) != 48 or len(questions) != 64 or len(texts) != 112:
        raise ValueError("Incomplete dev split or duplicate IDs")
    vectors = {}
    for key, digest, data in rows("vectors.tsv"):
        if key in vectors or hashlib.sha256(texts[key].encode()).hexdigest() != digest:
            raise ValueError(f"Duplicate or stale vector: {key}")
        values = struct.unpack("<512f", base64.b64decode(data, validate=True))
        length = math.hypot(*values)
        if not 0.999 < length < 1.001:
            raise ValueError(f"Invalid normalized vector: {key}")
        vectors[key] = [n / length for n in values]
    words = {key: terms(text) for key, text in texts.items()}
    for qid, group, gold, _ in questions:
        if (gold == "-" and group not in ("absent", "near_miss")) or (gold != "-" and gold not in passages):
            raise ValueError(f"Invalid label: {qid}")
        ratios = {p: len(words[qid] & words[p]) / max(1, len(words[qid])) for p in passages}
        distances = {p: 1 - sum(x*y for x, y in zip(vectors[p], vectors[qid])) for p in passages}
        lex = sorted((p for p in passages if ratios[p]), key=lambda p: -ratios[p])[:25]
        sem = sorted(passages, key=distances.get)[:25]
        yield qid, gold, [(p, ratios[p]) for p in lex], [(p, distances[p]) for p in sem]


def rank(lexical, semantic, policy):
    scores = {}
    for rank_id, (pid, coverage) in enumerate(lexical, 1):
        if coverage < policy.min_coverage:
            break
        scores[pid] = (coverage if policy.scale_lexical else 1) / (policy.offset + rank_id)
    for rank_id, (pid, distance) in enumerate(semantic, 1):
        if distance > policy.distance:
            break
        scores[pid] = scores.get(pid, 0) + policy.vector_weight / (policy.offset + rank_id)
    # Passage IDs follow the fixed document order, which breaks equal-score ties in SQL.
    return sorted(scores, key=lambda p: (-round(scores[p], 14), p))[:5]


def evaluate(cases, policy):
    ranks, false_positives = [], 0
    for _, gold, lex, sem in cases:
        result = rank(lex, sem, policy)
        if gold == "-":
            false_positives += bool(result)
        else:
            ranks.append(result.index(gold) + 1 if gold in result else 0)
    if len(ranks) != 48 or len(cases) - len(ranks) != 16:
        raise ValueError("Expected 48 answerable and 16 unanswerable questions")
    hits = sum(bool(r) for r in ranks)
    mrr = sum(1 / r for r in ranks if r) / len(ranks)
    utility = .45 * hits / 48 + .30 * mrr + .25 * (1 - false_positives / 16)
    return dict(policy=policy._asdict(), hitsAt1=ranks.count(1), hitsAt5=hits, mrrAt5=mrr,
                falsePositives=false_positives, utility=round(utility, 12))


def preference(row):
    p = Policy(**row["policy"])
    return (row["utility"], row["hitsAt1"], -row["falsePositives"], p.distance, -p.min_coverage,
            -abs(p.vector_weight - 1), not p.scale_lexical, -p.offset)


def main():
    cases = list(candidates())
    baseline = evaluate(cases, LEGACY)
    results = [evaluate(cases, Policy(*args)) for args in itertools.product(*GRID)]
    eligible = [r for r in results if r["hitsAt5"] >= baseline["hitsAt5"]
                and r["falsePositives"] <= baseline["falsePositives"]]
    winner = max(eligible, key=preference)
    policy = Policy(**winner["policy"])
    rankings = {qid: {"legacy": rank(lex, sem, LEGACY), "selected": rank(lex, sem, policy)}
                for qid, _, lex, sem in cases}
    report = dict(split="dev", baseline=baseline, selected=winner, eligible=len(eligible),
                  rankings=rankings, grid=results)
    OUTPUT.parent.mkdir(exist_ok=True)
    OUTPUT.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8", newline="\n")
    print(f"{len(eligible)} of {len(results)} policies eligible")
    print("baseline", baseline)
    print("selected", winner)


if __name__ == "__main__":
    main()
