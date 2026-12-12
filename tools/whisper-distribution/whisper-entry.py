import hashlib
import sys
from pathlib import Path

# WhisperLauncher uses isolated Python (-I), which ignores PYTHON* variables.
sys.stdout.reconfigure(encoding="utf-8")
sys.stderr.reconfigure(encoding="utf-8")

import whisper
from whisper.transcribe import cli


MODEL_DIR = Path(__file__).resolve().parent / "models"


def offline_checkpoint(url, _root, in_memory):
    checksum, filename = url.rsplit("/", 2)[-2:]
    checkpoint = MODEL_DIR / filename
    with checkpoint.open("rb") as source:
        if hashlib.file_digest(source, "sha256").hexdigest() != checksum:
            raise RuntimeError(f"Checksum inválido do modelo provisionado: {filename}")
    return checkpoint.read_bytes() if in_memory else str(checkpoint)


# Keep Whisper's original model name, alignment heads, and inference options.
whisper._download = offline_checkpoint
cli()
