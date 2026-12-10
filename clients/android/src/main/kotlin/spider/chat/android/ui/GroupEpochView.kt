package spider.chat.android.ui

import spider.chat.domain.GroupEpochState

// Рендер группового состояния эпох (F-z54/A3-O02) для UI: вход — ТОЛЬКО shared-модель
// GroupEpochState, никакой локальной деривации крипто-состояния клиентом. Видны
// member-visible последствия: каноническое поколение, кто в членстве (кто может
// читать сейчас), и для каких авторов self может расшифровать под каноническим gen.
data class GroupEpochView(
    val canonicalGen: ULong,
    val members: List<String>,
    // Авторы, чьи сообщения self может расшифровать под каноническим поколением.
    val selfReadableAuthors: List<String>
)

// Чистая функция: view из shared GroupEpochState + свой ключ. Тесты доказывают, что
// вывод зависит только от shared-модели.
fun groupEpochView(state: GroupEpochState, selfKeyHex: String): GroupEpochView =
    GroupEpochView(
        canonicalGen = state.canonicalGen,
        members = state.members(),
        selfReadableAuthors = state.members().filter { author ->
            state.canDecrypt(selfKeyHex, author, state.canonicalGen)
        }
    )

// Подпись для UI: поколение + кто может читать сейчас.
fun groupEpochLabel(view: GroupEpochView, selfKeyHex: String): String {
    val gen = view.canonicalGen.toLong()
    val readable = view.selfReadableAuthors.size
    // своё чтение под каноническим поколением — если хоть один автор доступен для расшифровки.
    val selfOk = view.selfReadableAuthors.isNotEmpty()
    return "поколение $gen, участников: ${view.members.size}, " +
        "читают сейчас: $readable, своё чтение: ${if (selfOk) "есть" else "ожидает ключей"}"
}
