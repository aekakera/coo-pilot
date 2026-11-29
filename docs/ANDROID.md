# Drive Copilot для Android

Тестовая сборка для Android 8.0 и новее открывает веб-интерфейс демосмены. [Опубликованный APK](https://github.com/aekakera/drive-copilot/releases/tag/v0.2.1-android)

## Установка

1. Скачайте `DriveCopilot.apk` и откройте его на телефоне. Если Android спросит, разрешите установку из этого источника.
2. Откройте Drive Copilot. Демосмена доступна без аккаунта и кода.
3. Во вкладке «Помощник» нажмите микрофон и разрешите доступ. Для голоса помощника включите звуковые подсказки и прибавьте громкость мультимедиа.

Если при выданном разрешении APK показывает «Микрофон недоступен», откройте [демосмену в браузере](https://drive-copilot.onrender.com/app). Для заказов, карты и серверного распознавания нужен интернет.

Для подключения к своему серверу нажимайте системную кнопку «Назад» до появления меню, затем выберите «Изменить сервер». Укажите HTTPS-адрес с доверенным сертификатом.

## Сборка в Windows

Нужны PowerShell 7, JDK в `PATH`, Android SDK Platform 37.0 и Build Tools 36.0.0. SDK и Build Tools можно установить через Android Studio.

```powershell
./scripts/build-android.ps1 -Sdk "$env:LOCALAPPDATA/Android/Sdk"
```

Используйте `-Server https://ваш-домен` для своего сервера, `-Platform` и `-BuildTools` для установленных версий SDK.

Скрипт создаёт `.runtime/android/DriveCopilot.apk`, проверяет выравнивание и подпись, затем выводит SHA-256. Сохраните `.runtime/android/local-test.jks`, чтобы обновлять APK поверх установленной сборки. Для магазина нужен ключ релиза.

Для установки по USB с разрешённой отладкой выполните:

```powershell
adb install -r .runtime/android/DriveCopilot.apk
adb shell am start -W ru.drivecopilot.mobile/.MainActivity
```
