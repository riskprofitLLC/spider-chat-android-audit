# shared/

Зона **A3 (domain)** — Kotlin Multiplatform commonMain: домен поверх core API,
конверты сообщений по контракту C1/C3, дедуп по (`author_key`, `seq`),
очереди отправки (outbox/WAL), состояние комнат по детерминированному apply.

Общий UI держится в commonMain; expect/actual только для платформенного
(уведомления, файловые пикеры, фоновый сервис).

Владелец каталога: агент A3. Интеграционные волны проводит A8.
Спека и контракты: `promts/plan-variant2.md`, `promts/contracts.md`.