"""Rebuild the offline retrieval fixture from local model files only."""

import argparse
import base64
import hashlib
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer


ROOT = Path(__file__).resolve().parents[3]
MODEL = ROOT / "target/k02-model"


def checked(name, sha256):
    path = MODEL / name
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != sha256:
            raise ValueError(f"Unexpected digest for {name}")
    return str(path)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--split", choices=("dev", "v1"), default="v1")
    data = ROOT / "src/test/resources/k02" / parser.parse_args().split
    tokenizer = Tokenizer.from_file(checked(
        "tokenizer.json", "48cea5d44424912a6fd1ea647bf4fe50b55ab8b1e5879c3275f80e339e8fae26"))
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    session = ort.InferenceSession(checked(
        "model.onnx", "69a0b846f4f116b5e6aabf9546ea6754d02264f3211a13a1bd69b31b8040749a"),
        options, providers=["CPUExecutionProvider"])
    rows = []
    for source in ("passages.tsv", "questions.tsv"):
        for line in (data / source).read_text(encoding="utf-8").splitlines():
            # The model receives only the final column. No labels or query-specific instructions.
            key, *_, text = line.split("\t")
            encoded = tokenizer.encode(text)
            inputs = {
                "input_ids": np.array([encoded.ids], dtype=np.int64),
                "attention_mask": np.array([encoded.attention_mask], dtype=np.int64),
                "token_type_ids": np.array([encoded.type_ids], dtype=np.int64),
            }
            cls = session.run(["last_hidden_state"], inputs)[0][0, 0]
            if cls.shape != (512,) or not np.isfinite(cls).all() or not np.linalg.norm(cls):
                raise ValueError(f"Invalid vector for {key}")
            vector = (cls / np.linalg.norm(cls)).astype("<f4")
            digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
            rows.append(f"{key}\t{digest}\t{base64.b64encode(vector).decode('ascii')}\n")
    output = data / "vectors.tsv"
    output.write_text("".join(rows), encoding="ascii", newline="\n")
    print(f"{len(rows)} vectors, SHA-256 {hashlib.sha256(output.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
