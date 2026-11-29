# Голос в Android-приложении

## Как проходит команда

Android записывает моно PCM 16 кГц через `AudioRecord`. Детектор речи анализирует кадры по 20 мс, ослабляет влияние низкочастотного гула и завершает фразу после 320 мс тишины. Приложение отправляет готовый WAV в `/api/transcribe`. Распознанный текст появляется в субтитрах. [AudioRecord](https://developer.android.com/reference/android/media/AudioRecord)

В FastAPI известные команды обрабатывают правила. Для свободной формулировки можно подключить Groq или локальный Ollama. Модель получает контекст видимой части смены и предлагает действие. Сервер проверяет это действие и сам считает ставки, выручку и спрос. [Настройка моделей](../API_KEYS.md)

Приложение использует установленный офлайн-голос Android для русского языка, если движок доступен. Иначе загружает WAV с сервера. Готовые короткие ответы кешируются в памяти приложения. Перед воспроизведением приложение проверяет актуальность реплики. `AudioTrack` сообщает, когда звук достигает первого звучащего кадра, и приложение отправляет время начала в журнал. [Голоса Android](https://developer.android.com/reference/android/speech/tts/Voice) · [События AudioTrack](https://developer.android.com/reference/android/media/AudioTrack#setNotificationMarkerPosition(int))

В режиме динамика запись продолжает получать кадры, а распознавание возобновляется через 200 мс после ответа. Во время озвучивания ответ можно прервать кнопкой микрофона. На проводных, USB- и совместимых BLE-гарнитурах прерывание работает и по голосу. Для голосового прерывания через динамик нужен тест эхоподавления на устройствах и в автомобиле. [Android AcousticEchoCanceler](https://developer.android.com/reference/android/media/audiofx/AcousticEchoCanceler)

## Варианты распознавания и синтеза

Облачные лимиты сверены 29 ноября 2026 года.

| Задача | Движок | Что учитывать |
| --- | --- | --- |
| Русское распознавание | Zipformer через sherpa-onnx | Используется на сервере. Текущая модель принимает фразу целиком, работает на CPU и не требует API-ключа. У библиотеки и исходной русской модели Apache 2.0. [sherpa-onnx](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/zipformer-transducer-models.html#sherpa-onnx-small-zipformer-ru-2024-09-18-russian) · [Лицензия библиотеки](https://github.com/k2-fsa/sherpa-onnx/blob/master/LICENSE) · [Карточка модели](https://huggingface.co/alphacep/vosk-model-small-ru) |
| Русское распознавание | Vosk Small RU или Groq Whisper Turbo | Vosk работает локально и имеет русскую модель на 45 МБ под Apache 2.0. Groq принимает аудио по API. На Free для Whisper Turbo указан лимит 20 запросов в минуту и 2 000 в сутки. Для сравнения нужны одинаковые записи коротких команд на фоне шума. [Vosk](https://alphacephei.com/vosk/models) · [Groq Speech to Text](https://console.groq.com/docs/speech-to-text) · [Лимиты Free](https://console.groq.com/docs/rate-limits) |
| Понимание свободной фразы | Groq `gpt-oss-20b` или Ollama с Qwen3 4B | У Groq Free указано 30 запросов в минуту и 1 000 в сутки для этой модели. У обеих моделей Apache 2.0. Ollama снимает зависимость от облачной квоты, но скорость зависит от компьютера с моделью. [Groq Free](https://console.groq.com/docs/rate-limits) · [gpt-oss](https://openai.com/index/introducing-gpt-oss/) · [Qwen3 4B](https://huggingface.co/Qwen/Qwen3-4B) · [Ollama](https://docs.ollama.com/api/openai-compatibility) |
| Русский синтез | Piper 1.8.0 с голосом Dmitri, eSpeak NG | Piper формирует WAV 22,05 кГц на CPU из оригинальных ONNX и JSON. eSpeak NG остаётся резервом с более механической интонацией. Оба движка распространяются по GPLv3. Условия на голос проверяются отдельно. [Piper](https://github.com/OHF-Voice/piper1-gpl) · [eSpeak NG](https://github.com/espeak-ng/espeak-ng#license-information) |
| Определение конца фразы | Детектор по энергии или Silero VAD | Детектор в APK обходится без весов. Silero VAD под MIT поддерживает ONNX и 16 кГц. Сравнивать детекторы стоит по числу ложных срабатываний на шум дороги, радио и разговоры пассажиров. [Silero VAD](https://github.com/snakers4/silero-vad) |

Для локального замера Piper использовали архив `vits-piper-ru_RU-dmitri-medium.tar.bz2` с SHA-256 `c86d0803737de13d441923ff3b3f309482fab8d7af3ec85949942809eb9a3660`. В карточке этой ревизии CC0 относится к русскому датасету. Базовый голос Lessac обучен на записях, условия которых исключают коммерческое применение самих записей. Перед распространением этой ревизии весов нужно отдельно проверить права. На Hugging Face уже есть переобученный Dmitri на другой базе. [Архив модели](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-ru_RU-dmitri-medium.tar.bz2) · [Условия Lessac](https://www.cstr.ed.ac.uk/projects/blizzard/2013/lessac_blizzard2013/license.html) · [Новая ревизия Dmitri](https://huggingface.co/rhasspy/piper-voices/commit/cf910fb59f1d79ab3b625a63993a108751c6c25d)

Саха тыла оставили за рамками этой сборки. Для распознавания можно сравнить Wav2Vec2 Sakha под Apache 2.0. Автор модели приводит 36,15% ошибок по словам на тесте Common Voice 8. Для синтеза есть MMS Sakha под CC BY-NC 4.0, поэтому для коммерческого выпуска нужен другой источник голоса или разрешение правообладателя. Качество коротких водительских команд на саха и смешанной речи ещё предстоит измерить. [Wav2Vec2 Sakha](https://huggingface.co/sammy786/wav2vec2-xlsr-sakha) · [MMS Sakha](https://huggingface.co/facebook/mms-tts-sah)

## Задержка

До смены голоса использовался Piper Dmitri. В четырёх локальных замерах без кеша медиана синтеза составила 232 мс. В одном прогоне Android от отправки тестовой фразы до начала звука прошло 2,06 с, включая 518 мс на распознавание. Целевая медиана от конца речи до начала ответа меньше секунды пока не подтверждена. [Ревизия Dmitri](https://huggingface.co/rhasspy/piper-voices/commit/cf910fb59f1d79ab3b625a63993a108751c6c25d)

Публичное демо использует женский голос VITS (диктор 0) через ONNX Runtime. Сервер озвучивает суммы и номера словами и возвращает WAV 16 кГц. Голос публикуется под Apache 2.0. [Карточка VITS](https://huggingface.co/utrobinmv/tts_ru_free_hf_vits_low_multispeaker/tree/0e9a39581aac24f21487004f7e4f6c4c8c441de2)

Медиану и 95-й процентиль можно посчитать по отметкам конца фразы и старта звука. Сделайте отдельные замеры на прогретом сервере, при холодном запуске и через мобильную сеть. Для сравнения можно подключить русскую потоковую модель sherpa-onnx и отправлять кадры PCM через WebSocket. Декодирование начнётся во время речи. Серверу потребуется хранить состояние распознавания между кадрами и восстанавливать его при обрыве. Команды со ставками должны ждать окончательной расшифровки. [Потоковые модели sherpa-onnx](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/)
