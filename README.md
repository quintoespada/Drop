# Drop
**No cables. No cloud. Just transfer.**

Drop is an early native app for transferring files between Android and Windows
on the same local network. It does not use an account, relay, analytics, or an
external service. Internet access is only needed initially for build tools and
dependencies, not for transferring your files.

**Текущие версии:** Windows 0.1.1, Android 0.1.2. С этими версиями передача проверена на реальных устройствах.

## Быстрый старт

1. Подключите телефон и ПК к одной домашней сети. ПК может быть подключён
   кабелем к тому же роутеру. Гостевой Wi‑Fi иногда изолирует устройства.
2. **Windows x64:** распакуйте весь архив, установите
   [.NET 10 Desktop Runtime x64](https://dotnet.microsoft.com/download/dotnet/10.0),
   если его нет, и запустите `Drop.exe`. Не отделяйте EXE от соседних файлов.
3. **Android 10 и новее:** установите тестовый APK из того же комплекта, если он
   приложен; иначе соберите его по инструкции ниже. Для первого теста
   оставьте Drop открытым на обоих устройствах.
4. Выберите найденное устройство. Если его нет в списке, укажите локальный
   IPv4-адрес, показанный на втором устройстве.
5. При знакомстве сравните **весь** код в обоих приложениях. Если он не
   совпадает или вы не видите второй экран, отклоните подключение.
6. На Windows перетащите файлы в окно или выберите их через кнопку. На Android
   можно открыть выбор файлов из Drop или выбрать **Поделиться → Drop**.
   На принимающей стороне подтвердите файл. Drop не открывает полученные
   файлы автоматически.

При первом запуске Windows может предложить доступ к сети. Разрешайте только
для доверенной **частной** сети. Не пробрасывайте TCP 38472 или UDP 38473 на роутере
и не разрешайте их на публичном профиле брандмауэра. Если ручной IP работает,
а автообнаружение нет, роутер или брандмауэр может фильтровать UDP broadcast.

## Сборка из исходников

Windows: установленный .NET 10 SDK, PowerShell в корне проекта:

```powershell
dotnet publish windows/Drop.Windows.csproj -c Release -r win-x64 --self-contained false
```

Android: JDK 17, Android SDK Platform 35 и Android Studio. Откройте каталог
`android/` в Android Studio или соберите через вложенный Gradle Wrapper:

```sh
cd android
./gradlew :app:assembleDebug
```

На Windows команда из папки `android`: `gradlew.bat :app:assembleDebug`.
Ожидаемый путь APK: `android/app/build/outputs/apk/debug/app-debug.apk`.
Тестовый APK не является релизной или магазинной сборкой. APK, собранный локально с другим ключом подписи, не обновит уже установленный экземпляр.

## Безопасность

Передача шифруется TLS с обеих сторон. При первом сопряжении сравните код на обоих экранах; имя устройства и IP сами по себе не подтверждают его подлинность. См. [протокол](protocol/README.md). Сборки, локальные настройки, сертификаты и ключи подписи не входят в репозиторий.

## Структура

- `windows/` — WPF-клиент и сетевое ядро .NET.
- `android/` — Kotlin / Jetpack Compose.
- `protocol/README.md` — общая спецификация протокола.
- `docs/preview.html` — интерактивный макет без доступа к сети.
- `tests/` — тесты реального сетевого ядра .NET через TLS loopback.

```sh
dotnet run --project tests/Drop.ProtocolSmoke.csproj
```

В **Настройках → Акцент** доступны мятный, голубой, сиреневый, янтарный и розовый. Выбор хранится отдельно на ПК и телефоне.

Постоянное фоновое ожидание на Android, возобновление прерванных передач, передача папок,
QR-сопряжение и автоприём не входят в первый прототип.
