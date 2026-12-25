#!/usr/bin/env python3
"""Generates a voice pack with navigation phrases, see README.md for the format.

The speech is made either by a local sherpa-onnx model or by any OpenAI compatible /audio/speech endpoint.
"""
import argparse
import io
import json
import os
import re
import urllib.request
import zipfile
from pathlib import Path

import numpy as np
import soundfile as sf

REPO = Path(__file__).resolve().parents[2]
STRINGS = REPO / "data/translations/sound-strings"
SPEED_LIMITS = [5, *range(10, 131, 10), *range(15, 126, 10)]
LANES = range(2, 9)
# Languages which are written differently, but may be pronounced by the same voice.
SAME_SPEECH = {"zh-Hans": ["zh-Hant"]}
OUTPUT_RATE = 24000


def load_strings(language):
    data = json.loads((STRINGS / f"{language}.json/localize.json").read_text(encoding="utf-8"))
    return {k: v["defaultMessage"] for k, v in data.items() if v["defaultMessage"] not in ("", "NULL")}


def phrases(strings):
    """Yields (id, text) of all the phrases without names of streets."""
    for key, text in strings.items():
        if key in ("onto", "take_exit_number"):  # They make no sense without a name.
            continue
        if "%1$s" not in text:
            yield key, text
            continue
        if key in ("speed_limit", "speed_camera_limit"):
            numbers = SPEED_LIMITS
        elif key.startswith("use_the_"):
            numbers = LANES
        else:
            continue
        for number in numbers:
            yield f"{key}_{number}", text.replace("%1$s", str(number))
    # "You are %1$s from the route" is played as a prefix followed by the distance.
    off_route = strings.get("route_not_recalculating", "")
    if off_route.endswith("%1$s"):
        yield "route_not_recalculating", off_route.replace("%1$s", "").strip()


def spoken(text):
    # A counted "2" is pronounced as "liǎng" instead of "èr".
    text = re.sub(r"(?<!第)(?<!\d)2(?=条|條)", "两", text)
    return text if text[-1] in "。.！!？?" else text + "。"


class SherpaBackend:
    def __init__(self, args):
        import sherpa_onnx

        d = Path(args.model_dir)
        fsts = ",".join(str(p) for p in sorted(d.glob("*.fst")) if "heteronym" not in p.name)
        if (d / "voices.bin").exists():
            model = sherpa_onnx.OfflineTtsModelConfig(
                kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(
                    model=str(d / "model.onnx"),
                    voices=str(d / "voices.bin"),
                    tokens=str(d / "tokens.txt"),
                    lexicon=",".join(str(p) for p in sorted(d.glob("lexicon*.txt"))),
                ),
                num_threads=os.cpu_count(),
            )
        else:
            model = sherpa_onnx.OfflineTtsModelConfig(
                vits=sherpa_onnx.OfflineTtsVitsModelConfig(
                    model=str(d / "model.onnx"), tokens=str(d / "tokens.txt"), lexicon=str(d / "lexicon.txt")
                ),
                num_threads=os.cpu_count(),
            )
        self.tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=model, rule_fsts=fsts))
        self.args = args

    def __call__(self, text):
        audio = self.tts.generate(text, sid=self.args.speaker, speed=self.args.speed)
        return np.asarray(audio.samples, dtype=np.float32), audio.sample_rate


class OpenAiBackend:
    def __init__(self, args):
        self.args = args

    def __call__(self, text):
        body = {
            "model": self.args.api_model,
            "voice": self.args.api_voice,
            "input": text,
            "speed": self.args.speed,
            "response_format": "wav",
        }
        headers = {"Content-Type": "application/json"}
        if key := os.environ.get("TTS_API_KEY"):
            headers["Authorization"] = f"Bearer {key}"
        request = urllib.request.Request(
            self.args.api_url.rstrip("/") + "/audio/speech", json.dumps(body).encode(), headers
        )
        with urllib.request.urlopen(request, timeout=120) as response:
            samples, rate = sf.read(io.BytesIO(response.read()), dtype="float32")
        return (samples.mean(axis=1) if samples.ndim > 1 else samples), rate


def polish(samples, rate):
    """Trims silence, makes the same loudness for all the clips and resamples them."""
    loud = np.flatnonzero(np.abs(samples) > 0.01 * np.abs(samples).max())
    margin = int(0.04 * rate)
    samples = samples[max(0, loud[0] - margin) : loud[-1] + 2 * margin]
    voiced = samples[np.abs(samples) > 0.02]
    gain = 0.12 / np.sqrt(np.mean(voiced**2))
    samples = samples * min(gain, 0.95 / np.abs(samples).max())
    if rate != OUTPUT_RATE:
        size = int(len(samples) * OUTPUT_RATE / rate)
        if rate > OUTPUT_RATE:  # A simple low-pass filter against aliasing.
            t = np.arange(-32, 33) * OUTPUT_RATE / rate
            window = np.sinc(t) * np.hamming(65)
            samples = np.convolve(samples, window / window.sum(), mode="same")
        samples = np.interp(np.linspace(0, len(samples) - 1, size), np.arange(len(samples)), samples)
    return samples


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", required=True, help="voice.json template: id, name, author, license, language, lines")
    parser.add_argument("--output", required=True, help="a directory or a .zip file")
    parser.add_argument("--model-dir", help="a directory with a sherpa-onnx VITS/MeloTTS or Kokoro model")
    parser.add_argument("--speaker", type=int, default=0)
    parser.add_argument("--api-url", help="for example http://localhost:8000/v1, the key is read from TTS_API_KEY")
    parser.add_argument("--api-model", default="tts-1")
    parser.add_argument("--api-voice", default="alloy")
    parser.add_argument("--speed", type=float, default=1.0)
    args = parser.parse_args()
    if bool(args.model_dir) == bool(args.api_url):
        parser.error("Set either --model-dir or --api-url")

    config = json.loads(Path(args.config).read_text(encoding="utf-8"))
    language = config["language"]
    backend = SherpaBackend(args) if args.model_dir else OpenAiBackend(args)

    todo = dict(phrases(load_strings(language)))
    clips = {text: f"clips/{key}.ogg" for key, text in todo.items()}
    for other in SAME_SPEECH.get(language, []):
        for key, text in phrases(load_strings(other)):
            if key in todo:
                clips.setdefault(text, f"clips/{key}.ogg")
    for event, lines in config.get("lines", {}).items():
        for i, text in enumerate(lines):
            if text not in clips:
                todo[f"line_{event}_{i}"] = text
                clips[text] = f"clips/line_{event}_{i}.ogg"

    files = {}
    for i, (key, text) in enumerate(todo.items()):
        print(f"[{i + 1}/{len(todo)}] {key}: {text}", flush=True)
        samples = polish(*backend(spoken(text)))
        buffer = io.BytesIO()
        sf.write(buffer, samples, OUTPUT_RATE, format="OGG", subtype="VORBIS")
        files[f"clips/{key}.ogg"] = buffer.getvalue()
    config["clips"] = clips
    files["voice.json"] = (json.dumps(config, ensure_ascii=False, indent=2) + "\n").encode()

    output = Path(args.output)
    if output.suffix == ".zip":
        with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as archive:
            for name, data in sorted(files.items()):
                archive.writestr(name, data)
    else:
        for name, data in files.items():
            path = output / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
    print(f"{len(files) - 1} clips, {sum(map(len, files.values())) / 2**20:.1f} MB")


if __name__ == "__main__":
    main()
