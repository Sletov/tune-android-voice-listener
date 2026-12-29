# GigaAM Voice — оффлайн-распознавание на Android 10+

Android-приложение в [android-app/](android-app/), которое принимает живое аудио по TCP от одного или нескольких источников и **расшифровывает его прямо на телефоне** моделью [GigaAM](https://github.com/salute-developers/GigaAM) через ONNX Runtime (CPU). Интернет/облако для инференса не требуются.

- **Не использует микрофон**: приложение само подключается к указанным `host:port` (режим `voice_server.py --connect HOST:PORT`), читает raw PCM и выводит распознанный текст на экране.
- **Несколько источников одновременно**: у каждого источника своё TCP-подключение и независимое состояние потокового распознавателя; текст подписывается тегом `[host:port]`. При обрыве — автопереподключение.
- **Все настройки — внутри приложения**: список источников и путь к модели задаются на экране **Settings** и сохраняются между запусками.
- **Текст выводится в приложении**: текущая фраза показывается в блоке **Recognized text**, завершённые реплики накапливаются в журнале **Transcription**, последняя строка также видна в уведомлении. Есть кнопка **Clear**.

## Формат входящего аудио

| Параметр | Значение |
| --- | --- |
| Транспорт | TCP (приложение — клиент, подключается к отправителю) |
| Контейнер | без заголовков, непрерывный поток |
| Кодек | raw PCM, s16le (знаковое 16-бит, little-endian) |
| Каналы | mono |
| Частота | 16000 Hz |
| Порт по умолчанию | 6000 |

Формат совпадает с исходным Python-проектом. Сегментация реплик — по тишине (пауза ~800 мс при RMS < 0.01, минимальная длина реплики 300 мс), как в [voice_server.py](voice_server.py).

## Быстрый старт

### 1. Экспортировать модель (один раз, на ПК)

Нужны Python с `torch` и `gigaam` (исходный репозиторий GigaAM рядом с этим каталогом подхватывается автоматически):

```powershell
cd android-app
python export_mobile_onnx.py --model v4_rnnt --out model --future-context-ms 160
```

Скрипт [export_mobile_onnx.py](android-app/export_mobile_onnx.py) создаёт потоковые графы ONNX (`*_stream_frontend.onnx`, `*_stream_step.onnx`), головы RNNT (`*_e2e_decoder.onnx`, `*_e2e_joint.onnx`), `*.streaming.json`, SentencePiece-токенизатор и конфиг/фильтрбанк mel-признаков (`mel_config.json`, `mel_filterbank.json`).

Затем **оквантуйте step-модель** — fp32-версия (~950 МБ) не укладывается в реальное время на телефонах среднего класса (RTF > 1, задержки распознавания растут со временем):

```powershell
pip install onnx onnxruntime
python quantize_step_onnx.py --in model/v4_rnnt_dynamic_stream_step.onnx --out model/step_int8.onnx
```

После этого замените step-файл квантованной версией под именем из `*.streaming.json` (`v4_rnnt_dynamic_stream_step.onnx`). Динамическое квантование (веса MatMul, QUInt8, per-channel) уменьшает модель до ~240 МБ и снижает RTF на sdm665 с ~1.2 до ~0.5; последовательность токенов на тестовом аудио идентична fp32. `frontend`/`decoder`/`joint` малы (3–5 МБ) и не квантовались.

### 2. Собрать APK

Открыть [android-app/](android-app/) в Android Studio (JDK 17, Android SDK 34) и выполнить **Build > Build APK(s)**, либо собрать из консоли (после `gradle wrapper`):

```powershell
cd android-app
gradlew assembleDebug
```

`minSdk = 29` (Android 10), `targetSdk = 31`. Инференс выполняется через `com.microsoft.onnxruntime:onnxruntime-android` (CPU).

### 3. Загрузить модель на телефон

Любой из способов:

- **архивом**: скопировать `gigaam-v4_rnnt-phone-model.zip` (или любой ZIP с файлами модели) на телефон и в приложении открыть **Settings → Import archive** — архив распакуется во внутренний каталог приложения (разрешения на хранилище не нужны);
- в приложении открыть **Settings → Import folder** и выбрать папку `model` через системный диалог — файлы скопируются во внутренний каталог приложения;
- скопировать содержимое `model` в `/sdcard/Android/data/net.sletov.gigaamvoice/files/model/` (например, через `adb push`), оставив путь по умолчанию;
- указать любой доступный приложению абсолютный путь в поле **Model directory** в **Settings**.

### 4. Настроить источники и запустить

1. **Settings → Audio sources**: добавить один или несколько `host` / `port` (по умолчанию `6000`) — список источников сохраняется сразу при добавлении/удалении (тап по строке в списке удаляет источник); кнопка **Save** сохраняет путь к модели и закрывает экран.
2. На главном экране нажать **Start**. Распознанный текст появится в **Recognized text** и в журнале **Transcription** с меткой источника.
3. **Stop** останавливает сервис; настройки сохраняются в SharedPreferences и подхватываются при следующем запуске. Изменение настроек во время работы перезапускает распознавание с новыми параметрами.

## Устройство приложения

| Файл | Назначение |
| --- | --- |
| [MainActivity.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/MainActivity.kt) | UI: статус, путь к модели, список источников, вывод распознанного текста, Clear |
| [SettingsActivity.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/SettingsActivity.kt), [Prefs.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/Prefs.kt) | Настройки источников и пути к модели, импорт папки через SAF, сохранение |
| [RecognitionService.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/RecognitionService.kt) | Foreground-сервис (`dataSync`): TCP-подключения, реконнект, сегментация по тишине, события с текстом |
| [GigaamOnnxRecognizer.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/GigaamOnnxRecognizer.kt) | Потоковый ONNX-инференс (`frontend` → `step`) и жадный RNNT-декодер (`decoder`/`joint`) |
| [MelFrontend.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/MelFrontend.kt) | Log-mel frontend, соответствующий `gigaam/preprocess.py` (`center=False`) |
| [SentencePieceTokenizer.kt](android-app/app/src/main/java/net/sletov/gigaamvoice/SentencePieceTokenizer.kt) | Декодирование токенов из `.model` |
| [AndroidManifest.xml](android-app/app/src/main/AndroidManifest.xml) | `minSdk 29`, разрешения `INTERNET` / `FOREGROUND_SERVICE_DATA_SYNC` / `POST_NOTIFICATIONS` |

Подробности по сборке и ограничениям — в [android-app/README_ANDROID.md](android-app/README_ANDROID.md).

## Проверка на ПК (отправка PCM в приложение)

Исходный Python-проект остался в каталоге как референс и удобный генератор аудиопотока. Например, отправить WAV как live PCM на телефон (`<PHONE_IP>:6000`):

```powershell
.venv\Scripts\python.exe test_client.py --host <PHONE_IP> --port 6000
```

`dummy_relay.py` позволяет протестировать клиентский режим без реального устройства (пересылает данные одного подключения всем остальным). `voice_server.py`, `config.py`, `test_keyword.py`, `test_silence.py`, `bench_cpu.py` — референсная реализация и тесты исходного сервера.

## Известные ограничения

- APK собран (`android-app/app/build/outputs/apk/debug/app-debug.apk`); инференс проверен на устройстве (Android 10, sdm665) с экспортированной моделью `v4_rnnt` (см. `model-for-phone/`).
- ONNX-входы/выходы привязаны по порядку графов GigaAM (`_build_inputs` / `_run` в `gigaam/onnx_utils.py`); для другой модели/варианта экспорта может потребоваться адаптация `GigaamOnnxRecognizer.kt`.
- `v4_rnnt` — тяжёлая модель. fp32 step-модель (~950 МБ) на sdm665 даёт RTF ~1.1–1.25: буфер входящего TCP растёт линейно, задержки распознавания увеличиваются со временем. Решение — int8-квантование step-модели ([quantize_step_onnx.py](android-app/quantize_step_onnx.py)): ~240 МБ, RTF ~0.5, токены идентичны fp32 на тестовом аудио. Дополнительно в `RecognitionService` есть страховка от накопления задержек: при разбухании буфера старые чанки отбрасываются (в логе `DROPPING`), а строка `perf(...)` в logcat каждые 10 с показывает RTF и разбивку по фазам (mel/frontend/step/decode). При нескольких одновременно активных источниках каждый держит собственный набор сессий/состояний — за памятью всё равно нужно следить.
- Приложение не раздаёт текст по TCP дальше: результат отображается только в интерфейсе и уведомлении.
