#!/usr/bin/env python3
"""
Тестовый клиент: отправляет WAV-файл на сервер как raw PCM-поток
(s16le, mono, 16 kHz) с реалтайм-пейсингом.

Пример:
    python test_client.py --host 127.0.0.1 --port 6000
"""

from __future__ import annotations

import argparse
import os
import socket
import sys
import time
import urllib.request

import soundfile as sf
import torch
import torchaudio

SAMPLE_RATE = 16000
SAMPLE_BYTES = 2
EXAMPLE_URL = "https://cdn.chatwm.opensmodel.sberdevices.ru/GigaAM/example.wav"


def ensure_example_wav(path: str) -> str:
    """Скачивает тестовое аудио GigaAM, если файла нет."""
    if not os.path.exists(path):
        print(f"Скачиваю тестовое аудио: {EXAMPLE_URL}")
        urllib.request.urlretrieve(EXAMPLE_URL, path)
    return path


def load_pcm(path: str) -> torch.Tensor:
    """WAV -> int16-тензор mono 16 kHz (resample/микс при необходимости)."""
    data, sr = sf.read(path, dtype="float32", always_2d=True)
    wav = torch.from_numpy(data).mean(1)  # микс каналов в mono
    if sr != SAMPLE_RATE:
        wav = torchaudio.functional.resample(wav.unsqueeze(0), sr, SAMPLE_RATE)[0]
    return (wav.clamp(-1, 1) * 32767).to(torch.int16)


def connect_with_retry(host: str, port: int, timeout_s: float) -> socket.socket:
    """Ждёт, пока сервер поднимется (на первом запуске он качает модель)."""
    deadline = time.monotonic() + timeout_s
    while True:
        try:
            sock = socket.create_connection((host, port), timeout=10)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            return sock
        except OSError:
            if time.monotonic() > deadline:
                raise SystemExit(
                    f"Сервер {host}:{port} не ответил за {timeout_s:.0f} с"
                )
            print("Сервер ещё не готов, жду 2 с...")
            time.sleep(2)


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Отправка WAV как raw PCM-потока на voice_server",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument(
        "wav",
        nargs="?",
        default="example.wav",
        help="WAV-файл (по умолчанию example.wav — скачается с CDN GigaAM)",
    )
    parser.add_argument("--host", default="127.0.0.1", help="Адрес сервера")
    parser.add_argument("--port", type=int, default=6000, help="Порт сервера")
    parser.add_argument("--chunk-ms", type=int, default=200, help="Размер чанка отправки (мс)")
    parser.add_argument(
        "--speed", type=float, default=1.0, help="Скорость отправки (1.0 = реалтайм)"
    )
    parser.add_argument(
        "--trailing-silence-ms",
        type=int,
        default=1200,
        help="Тишина в конце потока (мс), чтобы сервер закрыл реплику",
    )
    args = parser.parse_args()

    path = ensure_example_wav(args.wav)
    samples = load_pcm(path)
    duration = samples.numel() / SAMPLE_RATE
    print(f"Аудио: {path} ({duration:.1f} с) -> {args.host}:{args.port}")

    tail = torch.zeros(
        int(args.trailing_silence_ms * SAMPLE_RATE / 1000), dtype=torch.int16
    )
    samples = torch.cat([samples, tail])

    chunk_samples = max(1, args.chunk_ms * SAMPLE_RATE // 1000)
    sock = connect_with_retry(args.host, args.port, timeout_s=600)
    print("Подключился, отправляю поток...")
    try:
        start = time.monotonic()
        sent_samples = 0
        for i in range(0, samples.numel(), chunk_samples):
            chunk = samples[i : i + chunk_samples].numpy().tobytes()
            sock.sendall(chunk)
            sent_samples += len(chunk) // SAMPLE_BYTES
            target = start + sent_samples / SAMPLE_RATE / args.speed
            delay = target - time.monotonic()
            if delay > 0:
                time.sleep(delay)
    finally:
        sock.close()
    print(
        f"Отправлено {sent_samples / SAMPLE_RATE:.1f} с аудио, соединение закрыто"
    )


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(1)
