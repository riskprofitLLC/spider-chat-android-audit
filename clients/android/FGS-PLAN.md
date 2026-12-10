# clients/android — план Фазы 3: фоновое выживание swarm (A4)

## Компоненты
1. `service/SwarmKeepAliveService.kt` — ForegroundService под uid приложения
   (модель virtual-phone): startForeground с ongoing-уведомлением, остановка
   по stopService/действию «Стоп» в уведомлении.
2. `notify/Notifications.kt` — фабрика каналов и уведомлений:
   канал `spider.messages` (IMPORTANCE_HIGH) для входящих сообщений,
   канал `spider.service` (IMPORTANCE_LOW) для постоянного уведомления сервиса.
3. `MainActivity` — кнопки «Запустить сервис» / «Остановить сервис»
   (startForegroundService + stopService).

## Разрешения (AndroidManifest.xml)
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`
  (тип connectedDevice — p2p-связь с пирами), `POST_NOTIFICATIONS`.

## Целевые API
- minSdk 26 / targetSdk 36; тип сервиса объявлен в манифесте
  (`android:foregroundServiceType="connectedDevice"`) для API 34+.
- POST_NOTIFICATIONS запрашивается в рантайме на API 33+;
  startForeground с типом — через Build.VERSION_CODES.Q guard.

## Границы
- Только clients/android/**; корневые файлы не трогаем; UI остаётся заглушкой
  плюс кнопки сервиса; сборка проверяется assembleDebug.