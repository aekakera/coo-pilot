# Запуск Drive Copilot

## Windows

Нужны Python 3.13, Node.js 24 и npm. Из корня проекта:

```powershell
./scripts/start.ps1
```

Если `python` указывает на Microsoft Store, передайте полный путь к установленному Python.

```powershell
./scripts/start.ps1 -Python 'C:/путь/к/python.exe'
```

Откройте [http://127.0.0.1:8000](http://127.0.0.1:8000). Повторный запуск с `./scripts/start.ps1 -SkipInstall` использует готовую сборку и зависимости. В Linux и macOS выполните `sh scripts/start.sh`. Сервер читает `.env` при запуске и по умолчанию доступен только на этом компьютере.

## Проверка перед показом

Откройте смену № 102 и пройдите сценарий из README. Для замера задержки используйте скорость 1× и время из `log.csv`. [Порядок проверки](README.md#как-проверить-демосмену)

Для распознавания и озвучки на локальном сервере выполните `./.venv/Scripts/python.exe -m pip install -r requirements-voice.txt`. Укажите `ZIPFORMER_MODEL_PATH` или `VOSK_MODEL_PATH` для распознавания и `SUPERTONIC_MODEL_DIR` для озвучки. Активные модели видны в диагностике. [Загрузка и настройка моделей](API_KEYS.md) · [Состояние сервера](http://127.0.0.1:8000/api/health)

## Исторические данные и финальная смена

Небольшой ZIP с CSV можно загрузить через симулятор. Для большого архива или каталога используйте CLI:

```powershell
./.venv/Scripts/python.exe -m backend.drive_copilot.cli import 'C:/данные/финальная-смена.zip'
```

Импорт записывает таблицы в SQLite. После загрузки выберите смену в списке. Для финала нужны `feed_snapshots.csv` и `orders.csv`. При отсутствии `shifts.csv` смена начинается с первого события и заканчивается через 10 секунд после последнего.

В локальном `data_case` семь официальных CSV общим объёмом около 3,59 ГБ. Лимит распакованных CSV в ZIP составляет 1,5 ГБ, лимит загрузки через браузер составляет 256 МБ. Для набора целиком передайте каталог напрямую:

```powershell
./.venv/Scripts/python.exe -m backend.drive_copilot.cli import './data_case'
```

Проверочный импорт создал 35 705 смен. Координат в CSV нет, поэтому спрос отображается по номерам зон. CSV и полученную базу храните локально. [Результаты проверки](docs/VERIFICATION.md)

## Docker и разработка

```sh
docker build -t drive-copilot .
docker run --rm -p 127.0.0.1:8000:8000 -v drive-copilot:/data drive-copilot
```

Передайте `--env-file .env` перед именем образа для подключения облачных моделей. Для разработки запустите сервер командой `python -m uvicorn backend.drive_copilot.main:app --reload`, затем выполните `npm run dev` в папке `frontend`. Vite проксирует HTTP и WebSocket на порт 8000.

Активная смена хранится в памяти. SQLite сохраняет профили, импорт и строки журналов. Скачайте журнал перед перезапуском сервера или сменой сценария.

## Публичная демосцена

На HTTPS-хостинге соберите Dockerfile из `main`. Запустите демо вместо основного приложения, указав порт хостинга в `PORT`.

```sh
python -m uvicorn backend.drive_copilot.preview:create_preview --factory --host 0.0.0.0 --port ${PORT:-8000} --limit-concurrency 48
```

Для открытой демосцены задайте `DRIVE_DEMO_PUBLIC=1`. Демо загружает синтетические смены и выдаёт отдельную сессию каждому посетителю. Для закрытого просмотра используйте `DRIVE_DEMO_CODE` длиной от 16 символов. Переменные `GIGACHAT_AUTH_KEY` и `DRIVE_2GIS_RASTER_KEY` задаются в настройках хостинга. [Модели и ключи](API_KEYS.md)
