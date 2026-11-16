# 0A: допуск дикого NPC и повторная проверка прав

**16.11.2026, Hytale 0.7.7. Чистые правила и доверенный pre-contact backend
проверены; native квалификация неполна, 0A IN_PROGRESS, D13 OPEN.**
Пакет не создаёт питомца/controller/store-транзакцию. Контролируемое принятие,
освобождение и настоящий конфликт со сторонним модом ещё не приняты.

## Источники и граница доверия

Основание — GDD v0.8 §§10, 15 и ограничения AGENTS/ADR-001: чужие NPC сохраняются,
автоматический takeover/explicit transfer запрещены, конфликт даёт отказ.
Нормативный GDD/JSON не менялись, численные defaults не добавлялись.

Повторно прочитаны список классов и сигнатуры NPCEntity установленного JAR 0.7.4,
SHA-256 `23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`.
Текущий переход — [0.7.7](hytale-0.7.7.md); исследованные классы не изменились,
реестр/отказы повторно проверены. Role/motion controller/reservation API не дают общего подтверждённого
owner/primaryController/provenance API животных; DeployableOwnerComponent —
другая подсистема. Это ограниченный аудит, не доказательство отсутствия любого
возможного API во всём сервере.

Знакомые Role ID/модель, Frozen, отсутствие reservation/marker, UUID, checksum
или GEN1 не доказывают свободного controller и дикого происхождения.
`RoleProbeMarker` остаётся диагностикой; его формат/codec/ID не менялись.

## Правила чистого ядра

[AdoptionEvidence](../src/main/java/dev/ifelse/zirion/genesis/core/control/AdoptionEvidence.java)
и [WildAdoptionPolicy](../src/main/java/dev/ifelse/zirion/genesis/core/control/WildAdoptionPolicy.java)
не импортируют Hytale, не делают IO/RNG и не меняют NPC/геном/ресурсы.
Это внутренние доверенные серверные входы, не клиентский DTO или стабильный
Public API. Само имя источника/переданный флаг не доказывают его подлинность.

| Вход | Условие допуска / отказ |
| --- | --- |
| Request | operation + реальный actor + provider/world/entity + intent; только ADOPT, OBSERVE/AUTOMATIC отклоняются |
| Identity | Существующий WildCandidateRecord.NpcIdentity, не Ref/index/network ID |
| Origin | Только доверенный VANILLA_WILD; UNKNOWN/CONFLICT и Genesis/external/admin/import — отказ этому пути |
| Owner | Только положительно подтверждённый UNOWNED; UNKNOWN/CONFLICT/существующий owner запрещают новое принятие, даже тому же игроку |
| Controllers | Нужны непустые доверенные claims и полное покрытие; отсутствие компонента не означает UNCLAIMED |
| Конфликты | UNKNOWN/неполное покрытие, повтор source ID или разные primaryController ID запрещают допуск; нет выбора «последнего» мода |
| Заявленный controller | Внешний — отказ; Genesis — уже принят, новое wild adoption тоже запрещено |
| Диагностическая цель | Исключается отдельно, без присвоения ложной provenance |
| Допуски | Доступность, reservation clear, binding, проверенный возврат обычного поведения (v2), политика начального возраста, durable commit — только PASS |
| Authorization | Привязана ко всему Request; права и Before* только PASS, отказ/ошибка/таймаут запрещают следующий шаг |

Логический `genesis:primary_controller` обозначает будущий controller Genesis;
это проектный ID, не найденное поле Hytale, не Role ID и не diagnostic marker.
Идентификатор сам по себе не предоставляет полномочий. Claims сохраняются
immutable и сортируются по source; перестановка одинаковых наблюдений допустима.

`inspect(facts)` возвращает только NPC-блокеры. Даже пустой набор не проверяет
игрока и не разрешает принятие. `begin(request, facts, authorization)` даёт Denied
с immutable причинами или Ready с удержанным baseline. Ready создаётся policy,
но **не является** токеном прав, commit, controller claim или записью питомца.

`revalidate(ready, freshFacts, freshAuthorization)` повторяет проверки и сравнивает
полные факты/авторизацию. Изменение owner/controller/identity/допусков/прав/Before*
или их ревизии запрещает продолжение. StateVersion — epoch доверенного источника
и монотонная **ревизия состояния**, не число осмотров/timestamp/Ref index.
Она обязана меняться при релевантных изменениях, в том числе control/owner,
binding/политик/конфига и перезапуске источника. Authorization имеет свою версию.
Отсутствие версии запрещает Ready. Так обнаруживается ABA: видимые данные снова
прежние, но ревизия уже другая; epoch запрещает перенос baseline через restart.

Реализован [доверенный реестр и coordinator допуска](stage-0-v08-control-authority.md):
capability publishers, immutable snapshots, CAS/epoch, native actor/permission collector,
config/taming.enabled, async Before и повторный сбор на world executor. Входной
Before=PASS не принимается за подтверждение. Runtime источники произвольного vanilla wild,
внешнего ownership/control и полные native subject/authorization revisions ещё не
квалифицированы. Метаданные реестра не подменяют эти версии. Формулы доверия/тревоги
исполняет отдельный чистый resolver v0.8.
Свежесть входов — ответственность сервера; два вызова чистой функции не создают
атомарности ECS/store. Перечитывание до commit/активации, защита от изменения
после revalidate, CAS/idempotency/outbox и recovery требуют 0A/2A.

## Read-only серверный адаптер

[NpcAdmissionProbe](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NpcAdmissionProbe.java)
читает существующие UUID/NPC, активный UUID lookup и reservation в потоке мира.
`genesis:hytale_entity_store` — логическое пространство идентичности NPC,
не квалификация native storage для auto. Origin/owner/controller читаются из доверенного runtime реестра, если он установлен.
Для нового diagnostic fixture origin=ADMIN_FIXTURE и свой controller известен,
но внешнее покрытие/глобальный owner UNKNOWN; произвольный NPC остаётся UNKNOWN.
Native subject revision, gameplay bindings/restoration/initial age/store также UNKNOWN. Marker не
читается как источник прав; configured fixture дополнительно diagnosticTarget.
Результат — отказ до появления настоящих доверенных источников.

Scoped console команды используют прежние opt-in/точные UUID из
[стенда Wolf/Fox](stage-0-v07-species-probes.md), без выдуманного actor:

```text
genesisroleprobe load --world default --sectionX -27 --sectionY 3 --sectionZ 8 --then admission
genesiswolfblackprobe load --world default --sectionX -27 --sectionY 3 --sectionZ 8 --then admission
genesiswolfwhiteprobe load --world default --sectionX -27 --sectionY 3 --sectionZ 8 --then admission
```

Самостоятельное `admission --world default` требует уже загруженной цели.
Вызывается NPC-only inspect, не begin/права игрока/commit. Компоненты/controller/
геном/кандидат/предметы не меняются, загрузка секции остаётся асинхронной,
tick не ждёт диск/future. Read-only `/genesiscompat` также выводит локализованные
NPC-блокеры; dev permission и осмотр не считаются разрешением/согласием ADOPT.
Новый клиентский вывод в этом пакете не проверялся.

## Проверки и ограничения

**25.10.2026, 0.7.4:** read-only admission отклонил Fox и оба wolf fixture,
включая Fox с marker; полные before/after snapshots совпали, marker удалён.
Блокеры: неподтверждённые revision, origin, owner, controller, binding,
restoration, initial age и durable commit; diagnostic target не даёт прав.

JUnit проверяет доверенный положительный сценарий/revalidate, UNKNOWN/конфликты,
owner/controller, scope/подмену/ABA/epoch и отзыв прав/Before*. Внешний мод и
реальная игровая авторизация этими синтетическими входами не проверены.

Далее: квалифицировать vanilla wild и внешние источники, native subject/permission
revisions, настоящий Player/интеграции и durable commit. Обычный active reset
проверен в ограниченном [серверном сценарии](stage-0-v08-active-contact-reset.md),
без Native Ready; damage/death/ошибки/crash ещё открыты. Точный runtime AI snapshot не является обязательным условием;
[уточнение контакта](stage-0-v07-taming-contact.md).
До этого игровой допуск закрыт; наличие чистого policy не означает приручение.
