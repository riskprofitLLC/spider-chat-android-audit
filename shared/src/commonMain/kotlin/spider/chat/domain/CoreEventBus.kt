package spider.chat.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.shareIn

// Рассылка событий ядра всей аудитории домена (A3).
//
// Холодный источник событий (`RealTransportRepository.events()` опрашивает шлюз,
// каждый подписчик забирает события сам) отдаёт КАЖДОЕ событие ровно одному
// подписчику — тот, кто первым получил управление, забирает его из очереди,
// остальная аудитория молча недополучает (класс дефекта «отказ наблюдался только
// с одного приёмника», который A4 нашёл в сценарии ядра).
//
// Bus превращает источник в SharedFlow с единственным потребителем upstream:
// каждый подписчик видит ВСЕ события источника.
//
// Раздача идёт по WhileSubscribed, а не Eagerly: источник у нас pull-овый
// (`RealTransportRepository.events()` опрашивает шлюз ядра), и шлюз сам держит
// невыбранные записи до опроса. Пока подписчиков нет, опрос не идёт и ничего не
// теряется; как только аудитория подключилась — все накопившиеся события
// раздаются каждому. Eagerly с нулевым повтором начинал бы опрос до подключения
// аудитории и молча выбрасывал события в пустоту.
class CoreEventBus(
    source: Flow<CoreEvent>,
    scope: CoroutineScope,
    // Повтор последних событий для подключившихся позже подписчиков.
    // Ноль по умолчанию — только живые события; накопившееся в шлюзе не теряется
    // благодаря WhileSubscribed выше.
    replayEvents: Int = 0
) {
    val events: SharedFlow<CoreEvent> =
        source.shareIn(scope, SharingStarted.WhileSubscribed(), replayEvents)
}