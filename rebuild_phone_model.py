#!/usr/bin/env python3
"""Полная пересборка модели GigaAM для телефона (с нуля).

Что делает скрипт:
  1. Удаляет старые артефакты модели (.gigaam-int8-android/, zip, рабочий каталог).
  2. Клонирует репозиторий GigaAM в каталог проекта .gigaam; если каталог уже
     существует — проверяет в git изменения и подтягивает последние коммиты.
  3. Доустанавливает недостающие Python-пакеты (torch, onnx, gigaam).
  4. Экспортирует модель в ONNX fp32 (android-app/export_mobile_onnx.py). Веса
     модели при первом запуске скачиваются gigaam в ~/.cache/gigaam.
  5. Квантует step-модель в int8 (android-app/quantize_step_onnx.py). Для onnxruntime
     нет колёс под Python > 3.14, поэтому шаг квантования при необходимости
     выполняется изолированно через uv (Python 3.12 + onnxruntime 1.32).
  6. Консолидирует состояния step-графа в групповые тензоры
     (android-app/consolidate_stream_states.py) — без этого процесс убивается
     на Android 7 (переполнение JNI local reference table, лимит 512).
  7. Собирает .gigaam-int8-android/ — 8 файлов, которые читает приложение
     (step-модель — int8-версия, состояния консолидированы).
  8. Упаковывает gigaam-<модель>-phone-model.zip.

Запуск (из .venv проекта):
    python rebuild_phone_model.py
    python rebuild_phone_model.py --model v4_rnnt --future-context-ms 160
    python rebuild_phone_model.py --keep-work    # оставить fp32-экспорт после сборки
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Optional

ROOT = Path(__file__).resolve().parent
GIGAAM_REPO_URL = "https://github.com/salute-developers/GigaAM"

# Краткое имя кванта step-модели (android-app/quantize_step_onnx.py:
# quantize_dynamic, MatMul, per_channel, QUInt8). Определяет имя каталога
# собранной модели.
QUANT_SHORT = "int8"
# Каталог собранной модели для Android (скрытый, как клон .gigaam).
MODEL_DIR = ROOT / f".gigaam-{QUANT_SHORT}-android"

# Файлы, которые читает Android-приложение (см. android-app/README_ANDROID.md).
# Step-модель берётся квантованной (int8), остальные — как в fp32-экспорте.
PHONE_FILES = (
    "mel_config.json",
    "mel_filterbank.json",
    "{prefix}.streaming.json",
    "{prefix}_stream_frontend.onnx",
    "{prefix}_stream_step.onnx",
    "{prefix}_e2e_decoder.onnx",
    "{prefix}_e2e_joint.onnx",
    "{prefix}_e2e_tokenizer.model",
)


def run(cmd: list, env: Optional[dict] = None) -> None:
    print("+", " ".join(str(c) for c in cmd), flush=True)
    subprocess.check_call([str(c) for c in cmd], env=env)


def ensure_gigaam_repo() -> Path:
    """Возвращает путь к репозиторию GigaAM в каталоге проекта (.gigaam).

    Если каталог отсутствует — клонирует репозиторий. Если уже существует —
    проверяет в git новые коммиты и подтягивает их (fast-forward pull).
    """
    repo = ROOT / ".gigaam"
    if not (repo / ".git").is_dir():
        if repo.exists() and any(repo.iterdir()):
            raise SystemExit(
                f"Каталог {repo} не пуст и не является git-репозиторием — "
                "удалите его или укажите другое место"
            )
        print(f"Клонирую GigaAM в {repo}", flush=True)
        run(["git", "clone", GIGAAM_REPO_URL, repo])
        return repo

    # Каталог уже есть — проверяем изменения в git и пуллим свежие коммиты.
    run(["git", "-C", str(repo), "fetch", "--prune", "origin"])
    dirty = subprocess.run(
        ["git", "-C", str(repo), "status", "--porcelain"],
        check=True, capture_output=True,
        encoding="utf-8", errors="replace",
    ).stdout.strip()
    if dirty:
        print(
            f"ВНИМАНИЕ: в {repo} есть незакоммиченные изменения — "
            "pull пропущен",
            flush=True,
        )
        return repo
    behind = subprocess.run(
        ["git", "-C", str(repo), "rev-list", "--count", "HEAD..@{u}"],
        capture_output=True, encoding="utf-8", errors="replace",
    )
    if behind.returncode != 0:
        print(
            f"Не удалось сравнить {repo} с upstream — pull пропущен",
            flush=True,
        )
        return repo
    count = behind.stdout.strip()
    if count not in ("", "0"):
        print(f"В GigaAM новые коммиты ({count}) — выполняю pull", flush=True)
        run(["git", "-C", str(repo), "pull", "--ff-only"])
    else:
        print(f"GigaAM в {repo} уже актуален", flush=True)
    return repo


def ensure_deps(repo: Path) -> None:
    """Доустанавливает недостающие пакеты в текущее окружение Python."""
    import importlib

    missing = []
    for mod, pkg in (("torch", "torch"), ("onnx", "onnx")):
        try:
            importlib.import_module(mod)
        except ImportError:
            missing.append(pkg)
    if missing:
        print(f"Устанавливаю пакеты: {', '.join(missing)}", flush=True)
        run([sys.executable, "-m", "pip", "install", *missing])

    # gigaam: либо установлен в окружение, либо импортируется из репозитория
    # (для подпроцессов каталог репозитория передаётся через PYTHONPATH).
    sys.path.insert(0, str(repo))
    try:
        importlib.import_module("gigaam")
    except ImportError:
        print(f"gigaam не найден — устанавливаю из {repo}", flush=True)
        run([sys.executable, "-m", "pip", "install", str(repo)])


def subprocess_env(repo: Path) -> dict:
    env = os.environ.copy()
    pp = env.get("PYTHONPATH")
    env["PYTHONPATH"] = str(repo) + (os.pathsep + pp if pp else "")
    return env


def clean(work: Path, zip_path: Path) -> None:
    for p in (MODEL_DIR, zip_path, work):
        if p.exists():
            print("Удаляю", p, flush=True)
            if p.is_dir():
                shutil.rmtree(p)
            else:
                p.unlink()


def export(model: str, future_ctx_ms: int, work: Path, env: dict) -> None:
    work.mkdir(parents=True, exist_ok=True)
    run(
        [
            sys.executable,
            ROOT / "android-app" / "export_mobile_onnx.py",
            "--model", model,
            "--out", str(work),
            "--future-context-ms", str(future_ctx_ms),
        ],
        env=env,
    )


def quantize_cmd(quantize_python: Optional[str]) -> list:
    """Команда запуска квантования.

    onnxruntime не имеет колёс под Python > 3.14, поэтому если в текущем
    окружении его нет, шаг выполняется изолированно через uv
    (Python 3.12 + onnx + onnxruntime 1.32 — та версия, на которой
    собиралась модель для телефона).
    """
    script = ROOT / "android-app" / "quantize_step_onnx.py"
    if quantize_python:
        return [quantize_python, str(script)]
    try:
        import onnxruntime  # noqa: F401
        return [sys.executable, str(script)]
    except ImportError:
        pass
    if shutil.which("uv"):
        print(
            "onnxruntime недоступен в текущем окружении — квантование через "
            "uv (Python 3.12, onnxruntime 1.32)",
            flush=True,
        )
        return [
            "uv", "run", "--no-project",
            "--python", "3.12",
            "--with", "onnx", "--with", "onnxruntime==1.32.0",
            "python", str(script),
        ]
    raise SystemExit(
        "Для квантования нужен onnxruntime, но его нет в текущем окружении и "
        "uv не найден. Установите Python <= 3.14 с onnxruntime или uv, либо "
        "укажите интерпретатор через --quantize-python."
    )


def quantize(work: Path, prefix: str, env: dict, quantize_python: Optional[str]) -> Path:
    step_int8 = work / "step_int8.onnx"
    run(
        quantize_cmd(quantize_python)
        + ["--in", str(work / f"{prefix}_stream_step.onnx"), "--out", str(step_int8)],
        env=env,
    )
    return step_int8


def consolidate(work: Path, prefix: str) -> tuple:
    """Консолидирует состояния кэша step-графа в групповые тензоры (Android 7).

    На Android 7 (API 24) ART ограничивает JNI local reference table 512
    записями на нативный вызов, а onnxruntime-android оборачивает каждый вход
    и выход графа в новый Java-объект внутри одного run(): 59 входов + 58
    выходов step-графа переполняют таблицу, и процесс убивается SIGABRT
    («local reference table overflow»). На Android 8+ ограничения нет.
    Скрипт объединяет 54 состояний кэша в 3 групповых тензора (по форме) —
    численно точно (Slice/Concat). Подробности: android-app/consolidate_stream_states.py.
    """
    step_out = work / f"{prefix}_stream_step_consolidated.onnx"
    manifest_out = work / f"{prefix}_streaming_consolidated.json"
    run(
        [
            sys.executable,
            ROOT / "android-app" / "consolidate_stream_states.py",
            "--step", str(work / "step_int8.onnx"),
            "--manifest", str(work / f"{prefix}.streaming.json"),
            "--out-step", str(step_out),
            "--out-manifest", str(manifest_out),
        ],
    )
    return step_out, manifest_out


def assemble(work: Path, prefix: str, step_file: Path, manifest_file: Path) -> Path:
    """Собирает .gigaam-<квант>-android/ из fp32-экспорта + int8 step-модели."""
    out = MODEL_DIR
    out.mkdir(parents=True, exist_ok=True)
    step_fp32_size = (work / f"{prefix}_stream_step.onnx").stat().st_size
    for tpl in PHONE_FILES:
        name = tpl.format(prefix=prefix)
        if name.endswith("_stream_step.onnx"):
            src = step_file
        elif name.endswith(".streaming.json"):
            src = manifest_file
        else:
            src = work / name
        if not src.exists():
            raise SystemExit(f"Нет файла после экспорта: {src}")
        shutil.copy2(src, out / name)
        if name.endswith("_stream_step.onnx"):
            size = (out / name).stat().st_size
            if size * 2 > step_fp32_size:
                raise SystemExit(
                    "Квантование не сработало: размер step-модели не уменьшился "
                    f"({size} >= {step_fp32_size // 2})"
                )
    return out


def pack_zip(out: Path, zip_path: Path) -> None:
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(out.iterdir()):
            z.write(f, arcname=f.name)


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    ap = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.ArgumentDefaultsHelpFormatter
    )
    ap.add_argument("--model", default="v4_rnnt", help="Имя модели GigaAM")
    ap.add_argument(
        "--future-context-ms", type=int, default=160,
        help="Потоковый контекст модели (мс): 160 / 320 / 640",
    )
    ap.add_argument(
        "--work-dir", default=None,
        help="Каталог fp32-экспорта (по умолчанию build/model-export)",
    )
    ap.add_argument(
        "--keep-work", action="store_true",
        help="не удалять рабочий каталог после сборки",
    )
    ap.add_argument(
        "--skip-clean", action="store_true",
        help="не удалять старые артефакты перед сборкой",
    )
    ap.add_argument(
        "--quantize-python", default=None,
        help="интерпретатор для шага квантования (по умолчанию: текущий, "
             "если есть onnxruntime, иначе uv + Python 3.12)",
    )
    args = ap.parse_args()

    work = Path(args.work_dir) if args.work_dir else ROOT / "build" / "model-export"
    zip_path = ROOT / f"gigaam-{args.model}-phone-model.zip"

    repo = ensure_gigaam_repo()
    ensure_deps(repo)
    env = subprocess_env(repo)

    if not args.skip_clean:
        clean(work, zip_path)

    print("=== 1/5. Экспорт ONNX (fp32) ===", flush=True)
    export(args.model, args.future_context_ms, work, env)

    mel_cfg = json.loads((work / "mel_config.json").read_text(encoding="utf-8"))
    prefix = mel_cfg["model_prefix"]
    print(f"Префикс файлов модели: {prefix}", flush=True)

    print("=== 2/5. Квантование step-модели в int8 ===", flush=True)
    step_int8 = quantize(work, prefix, env, args.quantize_python)

    print("=== 3/5. Консолидация состояний step-графа (Android 7) ===", flush=True)
    step_cons, manifest_cons = consolidate(work, prefix)

    print(f"=== 4/5. Сборка {MODEL_DIR.name} ===", flush=True)
    out = assemble(work, prefix, step_cons, manifest_cons)

    print("=== 5/5. Упаковка zip ===", flush=True)
    pack_zip(out, zip_path)

    if not args.keep_work:
        shutil.rmtree(work, ignore_errors=True)

    print("\nГотово:", flush=True)
    for f in sorted(out.iterdir()):
        print(f"  {f.name:<48} {f.stat().st_size / 1e6:8.1f} МБ")
    print(f"  {zip_path.name:<48} {zip_path.stat().st_size / 1e6:8.1f} МБ")


if __name__ == "__main__":
    main()
