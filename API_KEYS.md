# Модели и ключи

## GigaChat

На сервере скопируйте `.env.example` в `.env` и задайте `GIGACHAT_CREDENTIALS`. Для личного доступа используется `GIGACHAT_SCOPE=GIGACHAT_API_PERS`. Android использует сервер Drive Copilot с гостевой сессией. Ключ хранится на сервере. [Получить ключ GigaChat](https://developers.sber.ru/docs/ru/gigachat/individuals-quickstart)

Соединение проверяется с сертификатом Минцифры из `config/gigachat-root.pem`. Если нужен другой доверенный PEM, укажите его через `GIGACHAT_CA_FILE`. После перезапуска проверьте модель в настройках помощника.

GigaChat отвечает на общие вопросы и может запросить чтение учебной смены. Стандартные команды, ставки, фильтры и расчёты выполняет симулятор. Для уточнений модель получает до трёх последних пар «вопрос — ответ» текущей учебной смены. Архивные заказы и данные пассажиров остаются в приложении.

Оставьте `GIGACHAT_MODEL` пустым для автоматического выбора или укажите точный ID из списка доступных моделей. Прежние переменные `GIGACHAT_AUTH_KEY` и `AGENT_GIGACHAT_AUTH_KEY` поддерживаются. Для совместимого API используйте `AGENT_GIGACHAT_BASE_URL` и его отдельный `AGENT_GIGACHAT_API_KEY`. [Проверка доступа и настройка агента](docs/AGENT.md#подключение-gigachat)

## Голос

Supertonic 3 озвучивает русские ответы без API-ключа. В APK встроены Vosk и два голоса Supertonic 3. Docker включает Zipformer и Supertonic 3. При локальном запуске вне Docker задайте `ZIPFORMER_MODEL_PATH` или `VOSK_MODEL_PATH` для распознавания и `SUPERTONIC_MODEL_DIR` для озвучки. Переменные `VITS_MODEL_DIR` и `PIPER_MODEL_PATH` подходят для прежних локальных моделей. [Сборка Android](docs/ANDROID.md) · [Конфигурация Docker](Dockerfile)

Для распознавания через Groq задайте `GROQ_API_KEY` и `GROQ_STT_MODEL` в `.env`. [Модели Groq STT](https://console.groq.com/docs/speech-to-text)

## Карта

На сервере задайте `DRIVE_2GIS_RASTER_KEY` для подложки и `DRIVE_2GIS_ROUTING_KEY` для маршрутов. Если один ключ даёт доступ к обоим API, заполните `DRIVE_2GIS_RASTER_KEY`. В автономном Android ключ вводится в настройках карты. [Подключение 2ГИС](docs/MAPS.md)
