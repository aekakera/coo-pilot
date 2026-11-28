# API и ключи DRIVE COPILOT

Для локального симулятора, расчёта рекомендаций и текстовых команд аккаунты и API-ключи не нужны. Облачные функции включаются ключами из серверного `.env`. Скопируйте `.env.example` в `.env`, впишите значения и перезапустите backend. Используйте аккаунты на бесплатных тарифах. Условия сверены 28 ноября 2026 года. [Инструкция запуска](SETUP_GUIDE.md) · [Сравнение технологий](research/technology.md)

## GroqCloud

Один ключ подключает облачную LLM для сложных запросов и распознавание русской речи. В проекте используются `GROQ_API_KEY`, `GROQ_LLM_MODEL=openai/gpt-oss-20b` и `GROQ_STT_MODEL=whisper-large-v3-turbo`.

1. Откройте GroqCloud, войдите или создайте аккаунт. [Вход и регистрация](https://console.groq.com/login)
2. Выберите проект в организации на тарифе **Free** и создайте отдельный ключ для демонстрации. Скопируйте его в `GROQ_API_KEY` в `.env`. [Ключи](https://console.groq.com/keys) · [Как устроены проекты](https://console.groq.com/docs/projects)
3. Сверьте доступные модели и лимиты своего аккаунта. [Лимиты в консоли](https://console.groq.com/settings/limits) · [Модели](https://console.groq.com/docs/models)

| Модель | Запросы | Дополнительные лимиты Free |
| --- | --- | --- |
| `openai/gpt-oss-20b` | 30 в минуту, 1 000 в сутки | 8 000 токенов в минуту, 200 000 в сутки |
| `whisper-large-v3-turbo` | 20 в минуту, 2 000 в сутки | 7 200 секунд аудио в час, 28 800 в сутки |

Карту на Free добавлять не требуется. Превышение квоты возвращает HTTP `429`. При ручном переходе на Developer требуется платёжный метод, а вызовы начинают тарифицироваться. HTTP-запросы приложения с ключом платной организации используют условия этой организации. Доступ из сети площадки в Якутске предстоит проверить. [Лимиты](https://console.groq.com/docs/rate-limits) · [Оплата](https://console.groq.com/docs/billing-faqs) · [Условия GroqCloud](https://console.groq.com/docs/legal/services-agreement)

Проверка ключа в текущей сессии PowerShell, где переменная `GROQ_API_KEY` уже задана. Команда перечисляет модели и расходует только запрос к каталогу.

```powershell
$groqHeaders = @{ Authorization = "Bearer $env:GROQ_API_KEY" }
(Invoke-RestMethod 'https://api.groq.com/openai/v1/models' -Headers $groqHeaders).data |
  Where-Object { $_.id -in 'openai/gpt-oss-20b', 'whisper-large-v3-turbo' } |
  Select-Object -ExpandProperty id
```

Для проверки распознавания запустите приложение с Groq и произнесите «Сколько заработал?». Для проверки LLM введите «Мне нужны поездки минимум за 350 рублей, а до пассажира максимум 2 километра» и проверьте два значения в фильтрах. Используйте тестовую смену. [API Groq STT](https://console.groq.com/docs/speech-to-text) · [Документация по данным](https://console.groq.com/docs/your-data)

## OpenRouter

Дополнительный провайдер LLM. Установите `OPENROUTER_API_KEY` и оставьте `OPENROUTER_MODEL=openrouter/free`. Бесплатный маршрутизатор подбирает доступную модель с нужными возможностями, поэтому модель, скорость и качество русского ответа могут меняться между запросами. [Free Models Router](https://openrouter.ai/openrouter/free)

1. Создайте аккаунт на тарифе Free. [Регистрация](https://openrouter.ai/sign-up) · [Тарифы](https://openrouter.ai/pricing)
2. В настройках ключей нажмите **Create API Key** и добавьте токен в `OPENROUTER_API_KEY` в `.env`. [Ключи](https://openrouter.ai/settings/keys) · [Быстрый старт](https://openrouter.ai/docs/quickstart)
3. Для выделенного теста OpenRouter оставьте незаполненными `GROQ_API_KEY` и `OLLAMA_MODEL`, перезапустите backend и повторите проверку составной команды с двумя фильтрами.

Free даёт 20 запросов в минуту и 50 в сутки без покупки кредитов. Карта не нужна. Вызовы с `openrouter/free` стоят $0. Платные модели, пополнение баланса и автопополнение меняют условия оплаты. При исчерпании квоты возможен `429`, в том числе от поставщика модели. Доступность зависит от страны и правил конкретного поставщика. Подключение из сети площадки не проверено. [Лимиты](https://openrouter.ai/docs/api_reference/limits) · [Оплата](https://openrouter.ai/pricing) · [Региональные ограничения](https://openrouter.ai/terms/)

Проверка ключа без генерации, когда `OPENROUTER_API_KEY` задан в текущей сессии PowerShell.

```powershell
$openRouterHeaders = @{ Authorization = "Bearer $env:OPENROUTER_API_KEY" }
(Invoke-RestMethod 'https://openrouter.ai/api/v1/key' -Headers $openRouterHeaders).data |
  Select-Object is_free_tier, free_model_daily_requests
```

## Локальные модели

- **Zipformer** для быстрого русского распознавания. Установите зависимости из `requirements-voice.txt`. Распакуйте архив `sherpa-onnx-small-zipformer-ru-2024-09-18` и задайте путь к каталогу в `ZIPFORMER_MODEL_PATH`. В русскоязычном режиме «Авто» локальный Zipformer имеет приоритет. Ключ, аккаунт и карта не нужны. [Список моделей sherpa-onnx](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/zipformer-transducer-models.html) · [Архив Zipformer](https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-small-zipformer-ru-2024-09-18.tar.bz2)
- **Ollama** для сложных текстовых запросов. Установите приложение, загрузите готовую `qwen3:4b-instruct` командой `ollama pull qwen3:4b-instruct` и задайте `OLLAMA_MODEL=qwen3:4b-instruct`. По умолчанию используется `OLLAMA_URL=http://127.0.0.1:11434`. Проверьте наличие модели командой `ollama list`. Модель занимает около 2,5 ГБ на диске. После загрузки локальный inference работает без ключа, аккаунта и платы за API. [Установка](https://ollama.com/download) · [Модель](https://ollama.com/library/qwen3:4b-instruct) · [Локальный API](https://docs.ollama.com/api/openai-compatibility)
- **llama.cpp и Qwen2.5 1.5B** как проверенный локальный вариант вызова функций в Windows. Распакуйте выпуск с `llama-server.exe` в `.tools/llama`, разместите GGUF-модель в `.runtime/models` и запустите `./scripts/start-llm.ps1 -Model './.runtime/models/файл.gguf'`. Скрипт создаёт локальный ключ в `.runtime/llama.key`. Задайте в `.env` `OLLAMA_URL=http://127.0.0.1:11435`, `OLLAMA_MODEL=qwen2.5:1.5b`, `OLLAMA_API_KEY_FILE=.runtime/llama.key`. Сервер слушает локальный адрес. Модель бесплатна и не требует аккаунта. Для сложных фраз качество ограничено. [Windows CPU-выпуск](https://github.com/ggml-org/llama.cpp/releases/tag/b12823) · [Формат вызовов](https://github.com/ggml-org/llama.cpp/blob/master/docs/function-calling.md) · [Модель GGUF](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF) · [Версия модели из Ollama Registry](https://ollama.com/library/qwen2.5:1.5b)
- **Vosk** для русского распознавания. Установите `python -m pip install vosk` в окружении backend. Распакуйте `vosk-model-small-ru-0.22` и укажите полный путь к каталогу модели в `VOSK_MODEL_PATH`. Модель весит 45 МБ и распространяется по Apache 2.0. Аккаунт, карта и API-ключ не требуются. [Загрузка модели](https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip) · [Каталог моделей](https://alphacephei.com/vosk/models) · [Установка Vosk](https://alphacephei.com/vosk/install)
- **Piper** для русского синтеза. Установите `python -m pip install "piper-tts>=1.5"` в окружении backend. Скачайте `ru_RU-dmitri-medium.onnx` и его `ru_RU-dmitri-medium.onnx.json` в один каталог. Укажите путь к `.onnx` в `PIPER_MODEL_PATH`. Аккаунт, карта и ключ не нужны. [Piper](https://github.com/OHF-Voice/piper1-gpl) · [Голос Dmitri](https://huggingface.co/rhasspy/piper-voices/tree/main/ru/ru_RU/dmitri/medium) · [Требования к версии](https://huggingface.co/rhasspy/piper-voices/blob/main/ru/ru_RU/dmitri/medium/MODEL_CARD)
- **Голоса устройства** для браузерного синтеза. Ключ и оплата не нужны. Доступные голоса зависят от браузера и ОС. Браузерное распознавание тоже не требует ключа приложения, но может обращаться к сервису браузера. Для автономного показа проверьте работу выбранного голоса с отключённой сетью. [Web Speech API](https://developer.mozilla.org/en-US/docs/Web/API/Web_Speech_API/Using_the_Web_Speech_API)
- **Саха тыла** в экспериментальном режиме. Установите `python -m pip install numpy transformers torch`. `SAKHA_ASR_MODEL=sammy786/wav2vec2-xlsr-sakha` включает распознавание, `SAKHA_TTS_MODEL=facebook/mms-tts-sah` включает синтез. Задайте `SAKHA_DOWNLOAD_MODELS=1` на время первой загрузки или укажите локальные каталоги с весами. `SAKHA_COMMANDS_PATH` и `SAKHA_RESPONSES_PATH` задают пути к словарям команд и озвучиваемых ответов, проверенных носителем. Ключ для открытых весов не нужен. MMS TTS распространяется по лицензии CC BY-NC 4.0. [Wav2Vec2 Sakha](https://huggingface.co/sammy786/wav2vec2-xlsr-sakha) · [MMS TTS Sakha](https://huggingface.co/facebook/mms-tts-sah)
