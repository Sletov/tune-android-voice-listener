"""Быстрый замер скорости инференса: сколько секунд обработки на 10 с аудио."""

import time

import gigaam
import torch

model = gigaam.load_model("v4_rnnt", device="cpu")
stream = gigaam.GigaAMStreaming(model, future_context_ms=160)

audio = torch.zeros(10 * 16000)  # 10 секунд тишины
chunk = 3200  # 200 мс

t0 = time.monotonic()
for i in range(0, audio.numel(), chunk):
    stream.transcribe_partial(audio[i : i + chunk])
stream.flush()
dt = time.monotonic() - t0
print(f"10.0 с аудио обработаны за {dt:.2f} с (RTF {dt / 10:.2f}, чанк 200 мс)")
