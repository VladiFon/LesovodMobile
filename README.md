# LesovodMobile

Мобильное приложение «Лесовод» для Android (полевые работы).

## Что это

Нативное Android-приложение на Kotlin + Jetpack Compose. Используется работниками в поле: смена, отчёты, карта, кубатурник, табель, заметки, фото, геометки и другие задачи. Приложение работает с сервером `Lesovod_pom`.

## Модули

- `app/` — основное приложение (`com.lesovod.mobile`).
- `kubaturnik/` — отдельное приложение «Кубатурник» (`com.lesovod.kubaturnik`).

## Как собрать (Windows)

Нужны Android Studio / Android SDK и JDK 17.

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :kubaturnik:assembleDebug
```

Тесты:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :kubaturnik:testDebugUnitTest
```

## Сервер

Адрес сервера настраивается в приложении (основной/запасной). По умолчанию используется `https://lesovodapipom.store/`. Приложение авторизуется через `/api/auth/worker-login` и работает с API сервера `Lesovod_pom`.

## Важные файлы

- `СВОДКА_КАРТА.txt` — подробная техническая сводка по экрану карты.
- `.github/workflows/` — сборка APK в GitHub Actions.
- `keystore/debug-shared.jks` — общий debug-keystore для согласованных debug-сборок.

## Связанные репозитории

- `Lesovod_pom` — сервер, база данных, веб-интерфейс, API.
- `Qgisconnectlesovodmodul` — плагин QGIS для обмена геоданными с сервером.
