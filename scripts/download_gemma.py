"""Download the official Gemma 4 E2B LiteRT-LM artifact for local demo setup.

Weights stay under ``models/`` (gitignored) and are never bundled into source control.
Hugging Face's Xet transport is used when installed, which is substantially faster
and resumable for the 2.6 GB model.
"""

from __future__ import annotations

from pathlib import Path

from huggingface_hub import hf_hub_download


REPO = "litert-community/gemma-4-E2B-it-litert-lm"
FILENAME = "gemma-4-E2B-it.litertlm"


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    models = root / "models"
    models.mkdir(exist_ok=True)
    path = hf_hub_download(
        repo_id=REPO,
        filename=FILENAME,
        local_dir=models,
    )
    print(path)


if __name__ == "__main__":
    main()
