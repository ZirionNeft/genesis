# 0A: допуск дикого NPC и повторная проверка прав

**16.11.2026, Hytale 0.7.7. Чистые правила и доверенный pre-contact backend
проверены; native квалификация неполна, 0A IN_PROGRESS, D13 OPEN.**
Контролируемое принятие/освобождение и конфликт со сторонним модом не приняты.

## Источники и граница доверия

Основание — GDD v0.8 §§10, 15 и ограничения AGENTS/ADR-001. Повторно прочитаны
сигнатуры NPCEntity JAR 0.7.4,
SHA-256 `23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`;
на [0.7.7](hytale-0.7.7.md) классы не изменились; реестр/отказы перепроверены.
Role/motion controller/reservation API не дают подтверждённого
owner/primaryController/provenance API животных — [аудит](stage-0-v07-api-audit.md).

Роль/модель/Frozen, отсутствие reservation/marker, UUID, checksum/GEN1 не
доказывают свободного controller/дикого происхождения — [граница
доверия](stage-0-v08-control-authority.md).

## Правила чистого ядра

[AdoptionEvidence](../src/main/java/dev/ifelse/zirion/genesis/core/control/AdoptionEvidence.java)
и [WildAdoptionPolicy](../src/main/java/dev/ifelse/zirion/genesis/core/control/WildAdoptionPolicy.java)
не импортируют Hytale, не делают IO/RNG и не меняют NPC/геном/ресурсы;
внутренние доверенные входы, не клиентский DTO и не стабильный Public API.

| Вход | Условие допуска / отказ |
| --- | --- |
| Request | operation + реальный actor + provider/world/entity + intent; только ADOPT, OBSERVE/AUTOMATIC отклоняются |
| Identity | Существующий WildCandidateRecord.NpcIdentity, не Ref/index/network ID |
| Origin | Только доверенный VANILLA_WILD; UNKNOWN/CONFLICT и Genesis/external/admin/import — отказ |
| Owner | Только положительно подтверждённый UNOWNED; UNKNOWN/CONFLICT/существующий owner запрещают новое принятие, даже тому же игроку |
| Controllers | Нужны непустые доверенные claims и полное покрытие; отсутствие компонента не означает UNCLAIMED |
| Конфликты | UNKNOWN/неполное покрытие, повтор source ID или разные primaryController ID запрещают допуск; нет выбора «последнего» мода |
| Заявленный controller | Внешний — отказ; Genesis — уже принят; новое wild adoption тоже запрещено |
| Диагностическая цель | Исключается отдельно, без присвоения ложной provenance |
| Допуски | Доступность, reservation clear, binding, проверенный возврат обычного поведения (v2), политика начального возраста, durable commit — только PASS |
| Authorization | Привязана ко всему Request; права и Before* только PASS, отказ/ошибка/таймаут запрещают следующий шаг |

Логический `genesis:primary_controller` — будущий controller Genesis:
проектный ID, не найденное поле Hytale, не Role ID и не diagnostic marker;
сам по себе полномочий не предоставляет. Claims сохраняются immutable и
сортируются по source; перестановка одинаковых наблюдений допустима.

`inspect(facts)` возвращает только NPC-блокеры; даже пустой набор не проверяет
игрока и не разрешает принятие. `begin(request, facts, authorization)` даёт
Denied с immutable причинами или Ready с удержанным baseline. Ready создаётся
policy, но **не является** токеном прав, commit, controller claim или записью
питомца.

`revalidate(ready, freshFacts, freshAuthorization)` повторяет проверки и
сравнивает полные факты/авторизацию. Изменение owner/controller/identity/
допусков/прав/Before* или их ревизии запрещает продолжение. StateVersion —
epoch доверенного источника и монотонная **ревизия состояния**, не число
осмотров/timestamp/Ref index. Она обязана меняться при релевантных изменениях,
в том числе control/owner, binding/политик/конфига и перезапуске источника.
Authorization имеет свою версию. Отсутствие версии запрещает Ready. Так
обнаруживается ABA: видимые данные снова прежние, но ревизия уже другая; epoch
запрещает перенос baseline через restart.

Реализован [доверенный реестр и coordinator допуска](stage-0-v08-control-authority.md);
формулы доверия/тревоги — отдельный чистый resolver v0.8.

## Read-only серверный адаптер

[NpcAdmissionProbe](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NpcAdmissionProbe.java)
читает существующие UUID/NPC, активный UUID lookup и reservation в потоке мира.
`genesis:hytale_entity_store` — логическое пространство идентичности NPC, не
квалификация native storage для auto. Diagnostic fixture: origin=ADMIN_FIXTURE,
свой controller известен, внешнее покрытие/глобальный owner UNKNOWN;
произвольный NPC, native subject revision, bindings/restoration/initial
age/store — UNKNOWN. Marker не источник прав; до появления доверенных
источников — отказ ([живые отказы](stage-0-v08-control-authority.md)).

Scoped console команды — прежние opt-in/точные UUID из [стенда
Wolf/Fox](stage-0-v07-species-probes.md), без выдуманного actor:

```text
genesisroleprobe load --world default --sectionX -27 --sectionY 3 --sectionZ 8 --then admission
genesiswolfblackprobe load --world default --sectionX -27 --sectionY 3 --sectionZ 8 --then admission
genesiswolfwhiteprobe load --world default --sectionX -27 --sectionY 3 --sectionZ 8 --then admission
```

Самостоятельное `admission --world default` требует загруженной цели;
вызывается NPC-only inspect, не begin/права/commit. Компоненты/геном/кандидат/
предметы не меняются, загрузка секции асинхронная, tick не ждёт диск/future.
Read-only `/genesiscompat` также выводит локализованные NPC-блокеры;
dev permission/осмотр — не разрешение/согласие ADOPT. Новый клиентский вывод не
проверялся.

## Проверки и ограничения

**25.10.2026, 0.7.4:** read-only admission отклонил Fox и оба wolf fixture,
включая Fox с marker; before/after snapshots совпали, marker удалён.
Блокеры: неподтверждённые revision/origin/owner/controller/binding/restoration/
initial age/durable commit; diagnostic target не даёт прав.

JUnit: положительный сценарий/revalidate, UNKNOWN/конфликты, owner/controller,
scope/подмена/ABA/epoch, отзыв прав/Before*. Внешний мод и реальная игровая
авторизация синтетическими входами не проверены.

Далее — [порядок квалификации](stage-0-v07-restoration-coverage.md); точный
runtime AI snapshot не обязателен ([уточнение
контакта](stage-0-v07-taming-contact.md)). До этого игровой допуск закрыт;
наличие чистого policy не означает приручение.
