# clients/android/

Зона **A4 (android)** — Compose Android клиент поверх общего кода из `shared/`.

Обязанности по плану (Фаза 3+): список чатов и диалог на общем UI из commonMain,
foreground-service под uid приложения для выживания swarm в фоне,
уведомления о входящих при работающем сервисе, интенты share-файлов,
камера и QR для спаривания устройств (blind-pairing по образцу keet-reference).

Целевые сборки ядра под этот клиент: arm64/x64 (`aarch64-linux-android`,
`x86_64-linux-android`) — выпускает A1 в составе крейта spider-core.

Владелец каталога: агент A4.
## Авторский ключ и DM-сессия (контракты C1/C2, находка аудита F-07)

Ядро **перезаписывает** `author_key` исходящего конверта публичным ключом своей
личности и подписывает его (`sign_envelope_bytes`). Поэтому клиент не имеет права
держать своего «демо-автора»:

1. `CoreIdentity.create()` (`data/CoreIdentity.kt`) зовёт uniffi `identity_create`
   и возвращает `key_bytes32_pubkey`. Вызов идёт **до** `core_start`: keypair
   транспорта берётся из созданной личности, после старта ключ не сменить.
2. Ключ прокинут в `RoomController` инъекцией `identityProvider` (в `MainActivity`)
   и используется для постройки конверта, цепи seq/prev_hash локального лога,
   показа «своих» сообщений и payload join (0x04).
3. Эхо своего конверта из ядра (тот же автор и seq, байты с подписью ядра) не
   дописывается вторым экземпляром — в лог уходит `своё эхо … дубль не пишем`.
4. Без нативной библиотеки (хостовые тесты) `identityProvider` даёт null, автор
   остаётся демо-ключом — прежнее поведение сохраняется.

События ядра читает **только** `RoomController`: очередь событий общая (mpsc),
второй сборщик украл бы часть событий. UI получает состояние по StateFlow
(`connectedPeers`, `channelStates`, `dmSessions`) через
`rememberConnectionSnapshot(controller)`.

Ядро присылает `PeerConnected` на любое соединение, включая bootstrap/relay.
Ключи инфра-узлов вычисляются из конфигурации сети (multiaddr `/p2p/<PeerId>` →
base58 → 32 байта после multihash-префикса); такие соединения помечаются в логе
как `(инфра-узел)` и **не** считаются пирами клиентов.

Автоотправка текста из intent-extra ждёт состояния канала `dm-established`
(рукопожатие Noise завершено) — без него кадр не расшифровывается получателем.
Таймаут 30 с (замер гейта Ф3: announce ~2 с, подключение desktop ~20-25 с),
затем отправка всё равно: pending-конверты доставит дренаж outbox.

## Сценарий Ф4 «комната + модерация» (контракт tests/e2e/room-moderation)

Стенд A8 запускает приложение с intent-extra (только в debug, гард F-15):

- `spider.chat.android.extra.ROOM_ID_HEX` — комната для входа;
- `spider.chat.android.extra.MODERATION_ACTION` — `mute|kick|ban`.

Клиент входит в комнату (`RoomController.joinRoom`), объявляет себя JOIN-конвертом
(0x04), ждёт DM-сессию и состав комнаты, затем отправляет операцию каждому
остальному участнику (`RoomController.moderate` через общий `moderationEnvelope`).
Операция на себя — отказ. Маркеры в logcat (текст обязан совпадать с desktop):

```
room joined <room_id_hex>
moderation sent type=0xNN target=<author_key_hex>
moderation applied type=0xNN target=<author_key_hex>
```

Проверка зоны:

```bash
./operator/gradle-lock.sh :clients:android:assembleDebug :clients:android:test
```

Ограничение зоны A4 снято (C2): seed-фраза хранится в `SeedVault` под шифром
AndroidKeystore, личность восстанавливается через `identity_restore` — при
перезапуске авторский ключ тот же, а не новый.
