# Выбор технологий DRIVE COPILOT V0.1

Документация сверена 28 ноября 2026 года. Облачные лимиты приведены по документации поставщиков. Запросы к API Groq и OpenRouter из рабочего окружения остановились на DNS, поэтому доступность инференса, задержка сети площадки и качество облачных ответов остаются непроверенными.

## Языковые модели

| Вариант | Возможности и решение |
| --- | --- |
| Groq `openai/gpt-oss-20b` | Основной опциональный облачный провайдер. Модель в production-каталоге. Есть вызовы функций, JSON и режим строгой схемы. Приложение задаёт `reasoning_effort=low` для коротких запросов. У Groq `tools` и строгий `json_schema` доступны в отдельных режимах, поэтому параметры вызова валидирует сервер приложения. [Каталог](https://console.groq.com/docs/models) · [Строгая схема](https://console.groq.com/docs/structured-outputs) · [Функции](https://console.groq.com/docs/tool-use/overview) |
| Groq `qwen/qwen3.8-27b` | Китайская многоязычная модель с `reasoning_effort=none`, инструментами и JSON. На Free те же 30 запросов в минуту и 1 000 в день. Карточка помечена Preview. Подходит для сравнения русского языка с основным вариантом. [Модель](https://console.groq.com/docs/model/qwen/qwen3.8-27b) · [Лимиты](https://console.groq.com/docs/rate-limits) |
| OpenRouter `openrouter/free` | Резерв для сложных запросов. Маршрутизирует по доступным бесплатным моделям и фильтрует их по требуемой поддержке инструментов и структурированного вывода. Лимиты Free и изменчивость кандидатов ограничивают повторяемость. [Модель](https://openrouter.ai/openrouter/free) · [Лимиты](https://openrouter.ai/pricing) |
| Alibaba Cloud Model Studio Qwen Flash | У компактных Qwen Flash есть вызовы функций и OpenAI-совместимый API. Пробные квоты новых аккаунтов действуют 90 дней для региона Singapore и обычно составляют 1 млн токенов на модель. По умолчанию после квоты включается тарификация, для её отсечения предусмотрен переключатель Free Quota Only. Интеграция отложена. [Функции](https://docs.modelstudio.console.alibabacloud.com/en/model-studio/qwen-function-calling) · [Бесплатная квота](https://www.alibabacloud.com/help/en/model-studio/new-free-quota) |
| DeepSeek `deepseek-flash` | Быстрая модель с отключаемым reasoning, JSON и функциями. Официальный API тарифицируется по токенам. Для текущей версии выбран бесплатный путь через Groq и OpenRouter. [Модели и цены](https://api-docs.deepseek.com/quick_start/pricing/) |
| GigaChat | Русскоязычная альтернатива с вызовом функций и Freemium для физлиц. В документации опубликован общий годовой лимит 365 млн токенов по четырём классам моделей. Действуют условия личного некоммерческого использования и ограничение в один поток. Нужна отдельная интеграция с OAuth. [Квоты](https://developers.sber.ru/docs/ru/gigachat/tariffs/individual-tariffs) · [Условия](https://developers.sber.ru/docs/ru/policies/gigachat-agreement/individuals) · [Ограничения](https://developers.sber.ru/docs/ru/gigachat/limitations) · [Авторизация](https://developers.sber.ru/docs/ru/gigachat/api/reference/rest/gigachat-api) |
| Ollama `qwen3:4b-instruct` | Локальный резерв после загрузки весов около 2,5 ГБ. Готовая модель и OpenAI-совместимый сервер, без обучения и ключей. Требования к RAM и задержка зависят от CPU/GPU и длины контекста, их нужно замерить на машине показа. [Модель](https://ollama.com/library/qwen3:4b-instruct) · [API](https://docs.ollama.com/api/openai-compatibility) |

Оценка заказа, команды с известными формулировками и применение действий работают в коде. Для сложного запроса внешняя LLM получает ограниченный контекст текущей смены. Русскую речь и ответы моделей можно сравнивать на одних командах, при закрытых окнах и на фоне автомобильного шума. Указанные провайдерами скорости генерации не описывают время от конца речи до начала ответа.

## Голос

- **STT.** Groq Whisper Turbo принимает готовый аудиофрагмент после VAD. Vosk с моделью `small-ru-0.22` работает локально, модель занимает 45 МБ. Faster Whisper поддерживает CPU `int8` и Silero VAD. Для оценки более тяжёлого варианта потребуется сравнить задержку и ошибки на одинаковых записях. [Groq STT](https://console.groq.com/docs/speech-to-text) · [Vosk](https://alphacephei.com/vosk/models) · [Faster Whisper](https://github.com/SYSTRAN/faster-whisper)
- **VAD.** Silero VAD предоставляет готовую модель для CPU и ONNX. WebRTC VAD классифицирует короткие PCM-кадры без загрузки весов. Эти варианты полезны для сравнительного теста в шумной машине. [Silero VAD](https://github.com/snakers4/silero-vad) · [WebRTC VAD](https://github.com/wiseman/py-webrtcvad)
- **TTS.** Локальный Piper с голосом Dmitri и браузерные голоса покрывают первые русские сценарии. Silero TTS предоставляет локальный русский синтез и отдельную коллекцию для языков СНГ. Публичные голоса Groq Orpheus перечислены для английского и саудовского арабского. [Piper](https://github.com/OHF-Voice/piper1-gpl) · [Silero TTS](https://github.com/snakers4/silero-models) · [Groq TTS](https://console.groq.com/docs/text-to-speech)
- **Готовый голосовой стек.** OpenVoiceOS показывает практический пример сменных STT/TTS и парсинга намерений. Для хакатона достаточно небольших адаптеров и своего контекста смены. [Архитектура OpenVoiceOS](https://github.com/OpenVoiceOS/ovos-core/blob/dev/docs/architecture.md)

## Саха тыла

| Вариант | Статус |
| --- | --- |
| Wav2Vec2 Sakha | Готовый `sammy786/wav2vec2-xlsr-sakha` с Apache 2.0. В карточке указано 36,15% WER на тестовой выборке Common Voice 8. Для проекта требуется проверка точности коротких команд и смешанной речи. [Карточка модели](https://huggingface.co/sammy786/wav2vec2-xlsr-sakha) |
| Omnilingual ASR | Meta включает `sah_Cyrl`. Лёгкая CTC-версия 300M занимает около 1,3 ГиБ при загрузке весов и около 2 ГиБ VRAM по таблице разработчика. Стоит сравнить с отдельной Sakha-моделью на локальной машине. [Код языков Meta](https://raw.githubusercontent.com/facebookresearch/omnilingual-asr/main/src/omnilingual_asr/models/wav2vec2_llama/lang_ids.py) · [Требования](https://github.com/facebookresearch/omnilingual-asr) |
| Meta MMS ASR / TTS | В `mms-1b-all` есть адаптер `sah`. Для синтеза доступен отдельный `facebook/mms-tts-sah`. Обе модели опубликованы под CC BY-NC 4.0. [ASR](https://huggingface.co/facebook/mms-1b-all) · [TTS](https://huggingface.co/facebook/mms-tts-sah) |
| Silero CIS | В моделях `v5_cis_base` и `v5_cis_base_nostress` заявлен якутский голос `sah_zinaida`. Публичная лицензия проекта содержит ограничение некоммерческого использования. [Русский и CIS TTS](https://github.com/snakers4/silero-models) · [Лицензия](https://github.com/snakers4/silero-models/blob/master/LICENSE) |
| Tabis Sakha SLM | Готовые локальные модели для якутско-русского перевода и диалога. Кандидат на отдельное сравнение качества. Для работы с командами нужны проверенные примеры и словарь носителя. [Tabis 1.0](https://huggingface.co/tabisai/tabis-1.0) · [Tabis 1.1 Experimental](https://huggingface.co/tabisai/tabis1.1-0.8b-experimental) |

## Развёртывание

Основной вариант показа — локальный backend. Он даёт доступ к SQLite и демоданным с той же машины и позволяет заранее загрузить голосовые модели. Внешние API можно включить после проверки сети площадки. Ключи, полные смены и логи остаются вне публичного демо.

| Площадка | Ресурсы и ограничения |
| --- | --- |
| Railway Free | До 1 vCPU, 0,5 ГБ RAM и 0,5 ГБ постоянного тома. $1 ресурсов в месяц, без карты, после исчерпания квоты сервис останавливается. Засыпает после 5–10 минут без исходящего трафика. WebSocket поддерживается, пограничный шлюз не ограничивает его длительность. Cold start конкретного контейнера и доступность из Якутска предстоит измерить. Вариант отдельного публичного демо на синтетических данных с HTTPS и постоянным томом. [Free](https://docs.railway.com/pricing/free-plan) · [Сеть](https://docs.railway.com/networking/public-networking/specs-and-limits) · [Тома](https://docs.railway.com/volumes) · [Аккаунт](https://railway.com/login) |
| Render Free | 0,1 CPU и 512 МБ. Останавливается через 15 минут без входящего трафика, пробуждение занимает около минуты. WebSocket поддерживается. Локальные изменения SQLite теряются при перезапуске. Пригоден для краткой демонстрации с предварительным прогревом и выгрузкой логов. [Free](https://render.com/docs/free) · [Ресурсы](https://render.com/docs/compute-plans) · [WebSocket](https://render.com/docs/websocket) |
| Google Cloud Run | Поддерживает Docker и WebSocket с тайм-аутом запроса до 60 минут. Бесплатная квота привязана к аккаунту оплаты, перерасход тарифицируется. Использование потребует отдельного решения по оплате и хранению. [Тарифы](https://cloud.google.com/run/pricing) · [WebSocket](https://docs.cloud.google.com/run/docs/triggering/websockets) |
| Fly.io | Пробный режим ограничен 2 часами VM или 7 днями, пробные VM останавливаются через 5 минут. Платёжный метод нужен для продолжения после пробного режима. [Free Trial](https://fly.io/docs/about/free-trial/) |
| Cloudflare Workers Free | 100 000 запросов в день, 10 мс CPU и 128 МБ на Worker. Перенос FastAPI-сервиса потребует смены среды исполнения и хранилища. [Лимиты](https://developers.cloudflare.com/workers/platform/limits/) |
