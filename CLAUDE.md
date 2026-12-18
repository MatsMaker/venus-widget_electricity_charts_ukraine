# VenusWidget (Android)

Kotlin + Compose (екран) + RemoteViews (віджет) + WorkManager. Пакет `com.example.venuswidget`.
Версії як у проєктах користувача (~/AndroidStudioProjects): AGP 9.2.1 (вбудований Kotlin, без kotlin-android),
Gradle 9.4.1, Kotlin 2.2.10, compileSdk 37, targetSdk 36, minSdk 26.

## Файли (`app/src/main/java/com/example/venuswidget/`)
- `MarstekClient.kt` — UDP-клієнт станції: `query()` з паузою/повторами, `discover()`; сокет прив'язаний до Wi-Fi.
- `StationRepository.kt` — опитування, визначення мережі (див. `../docs/grid-detection.md`), стан у SharedPreferences
  `station`, кеш графіка YASNO (TTL 30 хв), обрана черга.
- `ScheduleClient.kt` — HTTP до YASNO + розбір графіка (`Schedule.now()` — стан зараз і наступна зміна).
- `MonitorService.kt` — foreground-сервіс (`specialUse`), опитування раз на 2 хв (після невдач 5 → 10 хв), wake lock з таймаутом.
- `StatusWorker.kt` — WorkManager кожні 15 хв і по дотику до віджета; пропускає станцію, якщо сервіс працює.
- `StationWidget.kt` — віджет 3×2, дизайн «B · Шкала доби» (макети: https://claude.ai/artifact/FUvg3jJKN21gGrDVvnVuAy):
  пігулка факту + «ПОЗАПЛАНОВО» + заряд; смуга доби й іконка батареї (заливка за SOC, <20 % бурштинова) —
  Bitmap, що малюються в коді (`drawBar`, `drawBattery`);
  наступна зміна за графіком і відлік. Відлік свіжий лише настільки, наскільки часто віджет перемальовується (1 або 15 хв).
- `Notifications.kt` — канали, сповіщення «Зникла мережа / Мережа повернулась» з порівнянням із графіком.
- `BootReceiver.kt` — відновлює стеження після перезавантаження та оновлення додатка.
- `MainActivity.kt` — екран: стан, графік, пошук черги за адресою, перемикач стеження.

## Збірка й перевірка
- `JAVA_HOME=/snap/android-studio/current/jbr ./gradlew --no-configuration-cache assembleDebug lintDebug`
  (Gradle і SDK поза пісочницею: потрібен `dangerouslyDisableSandbox`).
- Емулятор: `Medium_Phone_API_37.0` (Android 17), запуск з `-no-window`. Емулятор у NAT 10.0.2.x:
  станцію не знаходить; для тесту прописати IP у `shared_prefs/station.xml` через `run-as`.
  Комп'ютер з емулятора — `10.0.2.2` (можна підняти імітацію станції на UDP 30000).
- Android 17 вимагає runtime-дозвіл `ACCESS_LOCAL_NETWORK`, інакше станція недоступна.

## Підводні камені
- **Не навантажувати станцію**: часте опитування й перебір /24 після кожної невдачі, схоже, перезавантажували її.
  Тому: спільний `Mutex` на всі запити в `MarstekClient`; автопошук не частіше 30 хв (широкомовно), перебір /24 — раз на 6 год
  або кнопкою «Знайти»; після невдачі не шукати одразу, а чекати наступного циклу.
- У розмітці віджета не можна `<View>` (RemoteViews його не підтримує, віджет не завантажиться): роздільники — `FrameLayout`. Lint `RemoteViewLayout` це ловить.
- `mipmap-anydpi-v26` не перейменовувати на `mipmap-anydpi` (lint радить, але збірка ламається).
- Після `installDebug` процес убивається — стеження перезапускає `MY_PACKAGE_REPLACED`.
