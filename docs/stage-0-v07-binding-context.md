# 0A: native context и параметры

**Проверено 28.10.2026 на Hytale 0.7.4.**
[NativeBindingContext](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeBindingContext.java)
и [NativeParameterPins](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeParameterPins.java)
включены в лабораторный NativeAiCheckpoint schema 12. Полный семантический binding
и RestorationPolicy.Ready ещё открыты.

**Актуальная игровая цель:** [контакт/обычный reset](stage-0-v07-taming-contact.md)
и [RestorationPolicy v2](stage-0-v07-restoration-contract.md). Точная временная
память AI для приручения не обязательна; эта страница описывает дополнительный
строгий диагностический стенд, а не необходимый объём игрового восстановления.

## Контракт

- Context descriptor сохраняет классы, все пути/aliases, native `index` и
  символические parent-ссылки. Родитель вне traversal включается через bounded
  parent-цепочку; текущий Role задан anchor. Чужой Role/класс, цикл, глубокая
  цепочка или недостижимая запись отклоняются. `parent/index` не записываются.
- Parameter descriptor читает **фактические final primitive/String/enum поля**
  каждого native узла, его parent-only объектов и Role anchor, включая наследование.
  Для каждого поля сохраняются owner/name/type/value. Это уже вычисленные значения;
  builder expressions повторно не исполняются. Дополнительно читается 21 проверенное
  объявление массивов настроек из allowlist в коде: диапазоны задержек/атак/движения,
  фильтры групп/размера стаи, цели reset instructions, preOrderedDirections и четыре
  String[] Role, `Role.headPitchAngleRange` и текущий `Role.armor`. Последний non-final:
  native `setArmor` меняет настройку, поэтому guard сравнивает её фактическое значение
  и отказывает при несовпадении; броню/инвентарь он не восстанавливает.
  Содержимое массивов копируется с сохранением порядка/null/типов; Java identity
  массива не закрепляется.
- Отдельные descriptors сохраняют `Map<String,String>` InteractionVars у Role и
  ActionAttack, `EnumSet<Attitude>` у EntityFilterAttitude и `EnumSet<NavState>` у
  SensorNav. Проверяется точное объявление поля, включая generic types/final.
  У карт сравниваются ключи/значения, у множеств — состав; порядок элементов
  множества/вставки карты и Java identity контейнера не закрепляются. Null, пустой
  контейнер и строка `"null"` различаются. Карты читаются только из allowlist точных
  JDK-классов, включая фактический native `Collections$UnmodifiableMap`; оболочка
  JDK сама по себе не доказывает provenance её delegate. Произвольные Map subclasses
  отклоняются. Static/synthetic, прочие контейнеры/объекты и non-final поля остаются
  открытым покрытием.
- [NativeParameterObjects](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeParameterObjects.java)
  читает только `ActionSpawnParticles.offset` и `modelParticlesProtocol`: точный
  Vector3d и упорядоченный ModelParticle[], включая systemId/scale/targetEntityPart/
  targetNodeName/detachedFromModel/clearParticlesOnRemove, Color, Vector3f positionOffset
  и Direction rotationOffset. Проверяются точные классы, superclass и все instance
  declarations пяти закрытых типов. Произвольные Vector3fc реализации, subclasses,
  новые/пропущенные поля и несовместимые вложенные типы отклоняются. В снимке только
  immutable значения; null/пустой массив/null-элемент различаются, identity/aliasing
  настроечных объектов не закрепляются. Значения не применяются обратно к native
  объектам: несовпадение запрещает restore выбранной памяти.
- [NativeSensorSelection](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeSensorSelection.java)
  проверяет final `SensorEntityBase.prioritiser/collector`, которые не входят в
  annotated traversal. Закрыты пять реализаций: Default/Attitude prioritiser и
  Default/CombatTarget/EncounterMember collector. Для Attitude сохраняются порядок
  `attitudeByPriority` и фактическая `attitudeToPriority`; дубликаты/неизвестные
  отношения и противоречие таблицы порядку дают отказ. Для EncounterMember сохраняется
  raw float `rememberFor`. У остальных реализаций constructor-параметров нет;
  точный класс и полный набор instance declarations проверяются до чтения значений.
  Null/чужие реализации отклоняются без вызова их методов. Это проверка выбранной
  конфигурации, не сохранение targets, support/memory refs, делегатов или их aliases.
- [NativeNpcGroups](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeNpcGroups.java)
  связывает `SensorCount`/`EntityFilterNPCGroup.includeGroups/excludeGroups` с
  фактическим составом native NPCGroup. Для каждого используемого индекса сохраняются
  asset ID и развёрнутый набор member index → kind/name, включая Player/Self и
  имена BuilderManager. Читается готовая flattened table, которую использует
  `tagInSet`: nested includes/excludes/globs уже применены самим Hytale.
  Пустая существующая группа допустима; отсутствующая группа/неизвестный symbol,
  неполное/лишнее покрытие ссылок, чужой lookup или неподдержанный layout дают отказ.
  Копируется одна опубликованная native table; повторно проверяются её identity,
  выбранные asset objects/ID и snapshot symbol registry. Обнаруженная замена во
  время чтения даёт отказ. Это не блокировка reload и не доверенная revision/lease.
  Production reader использует живые registries; `readObjects` отдельно возвращает
  лишь неполные значения узлов для изолированных native fixture/codec проверок.
- `long` хранится точной десятичной строкой; `float/double` — raw IEEE bits,
  включая signed zero/NaN payload. Null отличается от строки `"null"`.
  Scalar values immutable; произвольные getters/toString и запись final полей
  не вызываются. Для внешних групп используются проверенные native lookup API.
- Общий checkpoint проверяет **все десять preflight до первой записи**,
  сначала context и параметры. Несовпадение запрещает восстановление выбранной
  памяти. Новые native объекты с теми же связями/значениями принимаются.
  Все чтения и ephemeral write-планы выполняются в одном callback мира.
- Context schema 1 и Parameters schema 6 закрыты. Context: до 4096 объектов/путей,
  parent depth 128, восемь anchors. Parameters: до 4104 записей, 128 полей на
  объект, 32768 pins; строка до 4096 символов. Контейнер — до 1024 элементов/пар,
  общий предел — 65536 значений; пара карты считается двумя значениями, каждый
  элемент object array — одной позицией плюс scalar-поля его закрытой структуры;
  selection — число отношений/индексов плюс rememberFor, если он есть.
  Дополнительно: до 256 используемых NPCGroup, до 4096 members в одной и 65536
  суммарно; имена до 256 символов. Общий payload — до 2 MiB.
  Общие schema 1–11 и прежние Parameters schema 1–5
  отклоняются без миграции. Генетический GEN1 не менялся.
- SHA-256 context связывает descriptors, но сам не закрепляет определения/ассеты.
  Отдельные NPCGroup pins охватывают лишь используемое эффективное membership;
  исходные файлы/версии Role, остальные asset dependencies и общие attitude rules открыты.
  Native world/entity/operation/profile scope остаётся лабораторным.

## Проверка и ограничения

Native JUnit проверяют topology/aliases/parent-only closure, inherited scalar и
enum pins, новую привязку объектов, сохранение mutable memory при чтении,
precision/null/bit encoding, независимость копий контейнеров, исключение runtime-массивов,
closed/bounded codec и отказ до записи Timer при несовпадении scalar/array/map/set/object pins.
Debugger подтвердил равный graph при разных index, равный context при разных
порогах SensorTimer и равные scalar pins при разных массивах ActionResetInstructions.
Для EntityFilterAttitude debugger подтвердил прежний пробел: `IGNORE` и `HOSTILE`
давали одинаковые pins. Теперь различие состава множества запрещает restore.
Для ActionSpawnParticles подтверждены одинаковые прежние pins при разных native
targetNodeName `Head`/`Tail`; теперь различие запрещает restore. Тесты проверяют
каждое поле ModelParticle и вложенных значений, raw float bits, независимость копии,
отказ чужим реализациям до getters и разные double offsets при равных float packets.
Native `selection_check` на отдельных SensorEntity подтвердил прежний пробел:
HOSTILE/NEUTRAL и NEUTRAL/HOSTILE давали равные context/scalar/parameter descriptors,
но HOSTILE имел фактический priority 0/1. После исправления одинаковая перестройка
принимается, изменённый порядок, collector implementation или rememberFor вызывают
отказ до записи отдельного настоящего Timer. Sensor execution/сбор целей не вызываются;
selected payload и serialized fixture до/после проверки равны.
Для NPCGroup debugger подтвердил одинаковые прежние pins и номер группы при
`tagInSet(7,Fox)=true/false`. Теперь различие состава или имени symbol запрещает
restore до записи Timer. Native JUnit покрывают nested include/exclude/glob,
Player/Self, независимость копии, пустую/отсутствующую группу, замену таблицы при
чтении, closed codec, полноту ссылок и пределы групп/members.

На новых Frozen Fox/Wolf_Black/Wolf_White проверены 556/669/669 узлов и
2526/3009/3009 scalar pins, 50/64/64 array pins, по две карты, 27/26/26 множеств
и по восемь object pins; 48/50/50 selection pins. Группы, на которые ссылаются
проверенные массивы, прочитаны из живых registries: 2/1/1 определения с 19/1/1
members суммарно. Они совпали после перестройки Role.
Context/параметры совпали после обычного возврата и
обоих отказов add/source rebuild; выбранный AI payload восстановился целиком,
NPC/UUID и serialized baseline сохранены. Fixture удалены, lab JVM остановлены;
основной мир не менялся. Логи — в игнорируемом
`run/genesis-npc-failure-lab/console-groups-*-20261028.log`.

Working arrays Wander.walkDistances/walkDirections и MaintainDistance.desiredDistanceRange/
thresholdDistanceRangeSquared меняются во время исполнения и не входят в config pins.
Аналогично runtime-векторами остаются DeferrableAction.scratch и все шесть векторов
HeadMotionAim (включая startOffset/targetOffset). Их сохранение, прочие object arrays/maps/sets/refs и остальные
непокрытые параметры остаются открыты. Также нужны transitive role/asset pins,
правила reload/overrides/времени и связь с Request/revision/epoch/checkpoint provider.
BuilderManager хранит static и общие dynamic dependencies; это не per-NPC trace
исполненных ветвей. Путь JSON или ссылка на BuilderInfo не доказывают effective
конфигурацию конкретного NPC. Эти ограничения важны для строгого диагностического
restore, но не требуют расширять его до полного AI codec ради приручения.
Игровой приоритет — [обычный reset, права, контакт и важные данные](stage-0-v07-restoration-coverage.md).
