# Модели и ключи

## GigaChat

На сервере скопируйте `.env.example` в `.env` и задайте `GIGACHAT_AUTH_KEY`. Для личного проекта используются `GIGACHAT_SCOPE=GIGACHAT_API_PERS` и `GIGACHAT_MODEL=GigaChat-2`. Android по умолчанию использует публичный сервер Drive Copilot. «Голос и язык → Свой ключ GigaChat» включает прямое подключение. Клиент хранит личный ключ в зашифрованном виде на телефоне. [Получить ключ GigaChat](https://developers.sber.ru/docs/ru/gigachat/individuals-quickstart)

Соединение проверяется с сертификатом Минцифры из `config/gigachat-root.pem`. Если нужен другой доверенный PEM, укажите его через `GIGACHAT_CA_FILE`. После перезапуска проверьте модель в настройках помощника.

GigaChat отвечает на общие вопросы и может запросить чтение смены. Ставки, фильтры и расчёты выполняет симулятор. В синтетической демосцене GigaChat получает проверенное подтверждение и выбирает допустимую формулировку. Для уточнений модель получает до трёх последних пар «вопрос — ответ» текущей демосессии. Архивные заказы и данные пассажиров в запрос не входят.

## Голос

Supertonic 3 озвучивает русские ответы без API-ключа. В APK встроены Vosk и два голоса Supertonic 3. Docker включает Zipformer и Supertonic 3. При локальном запуске вне Docker задайте `ZIPFORMER_MODEL_PATH` или `VOSK_MODEL_PATH` для распознавания и `SUPERTONIC_MODEL_DIR` для озвучки. Переменные `VITS_MODEL_DIR` и `PIPER_MODEL_PATH` подходят для прежних локальных моделей. [Сборка Android](docs/ANDROID.md) · [Конфигурация Docker](Dockerfile)

Для распознавания через Groq задайте `GROQ_API_KEY` и `GROQ_STT_MODEL` в `.env`. [Модели Groq STT](https://console.groq.com/docs/speech-to-text)

## Карта

В окружении сервера задайте `DRIVE_2GIS_RASTER_KEY`. В автономном Android ключ вводится в настройках карты. [Подключение 2ГИС](docs/MAPS.md)
