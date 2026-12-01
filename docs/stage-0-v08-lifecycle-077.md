# 0A: restart и естественный unload/load Fox/Wolf на 0.7.7

**DONE 16.11.2026, Hytale 0.7.7: ограниченный серверный сценарий для трёх
Frozen fixture.** 0A IN_PROGRESS, D13 OPEN. Клиент, активная попытка приручения,
crash recovery и квалификация store этим результатом не принимаются.

## Результат

| Профиль | Штатный save/stop/start | Естественный UNLOAD/LOAD | Marker/operation/snapshot | Возврат source и очистка | Чтение после очистки с диска |
| --- | --- | --- | --- | --- | --- |
| Fox | PASS | PASS | PASS | PASS | PASS |
| Wolf_Black | PASS | PASS | PASS | PASS | PASS |
| Wolf_White | PASS | PASS | PASS | PASS | PASS |

Проверены точные артефакты [перехода 0.7.7](hytale-0.7.7.md): JDK 25,
server JAR SHA-256 `6f87420b524162d27dc7cd734e5575850e5dbf5eb94b659f17d6cac4df932d4d`
и Assets.zip той же установленной release-пары. Runtime plugin JAR совпал с build.
Все процессы завершены штатной stop с exit 0. `verifyDevelopment` PASS:
**626 JUnit / 39 Python валидатора / 25 reference**, без ошибок/пропусков.

Изолированный localhost-сервер без игроков использовал отдельную копию технического
мира. Fox взята из копии прежнего тестового мира; два волка подготовлены штатной
opt-in командой создания новых Frozen fixture. Во время проверяемых рестартов
создание выключено: загрузка не заменяется спавном другой особи. Для каждого
профиля сохранялись один world/entity UUID и одна операция marker. Основные миры
и старые артефакты не перезаписывались. Геномы/питомцы/права не создавались.

## Что именно сохранилось

Сравнивались отдельные свежие `entity dump` для конкретного UUID после каждой
границы: весь сериализованный BSON/JSON, включая root и **все** Components.
Внешность/роль не использовались вместо проверки идентичности.

- После restart и после естественного unload/load снимок полностью равен снимку
  alias-роли перед restart; marker, operation ID и строка Snapshot точны.
- После возврата source снимок равен состоянию после установки marker.
- После удаления marker, read-only admission и ещё одного save/stop/start
  снимок полностью равен исходному baseline; marker отсутствует и после чтения с диска.
- Сохранились UUID, текущие HP/Oxygen и сериализованные stats/modifiers, модель,
  индивидуальный масштаб, transform/leash, Frozen, инвентарные компоненты и native NPC data.
  Наблюдавшиеся HP — 38 у Fox и 100 у каждого волка; они не заменены значением
  по умолчанию при загрузке. Это значения fixture, не таблица баланса.

Инвентари fixture были пустыми: сохранение настоящего груза/конкурентных переносов
этот прогон не квалифицирует. XP/геном/постоянный прогресс питомца здесь не подключены;
чужой мод и его runtime-only данные не имитировались. Равенство сериализации
не означает полного сохранения памяти AI, подписок или внутренних таймеров.
Snapshot назад не применяется: это только сравнение свидетельств.

## Как подтверждена настоящая выгрузка

[RoleLifecycleProbe](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleLifecycleProbe.java)
— read-only RefSystem для явно сконфигурированных world/entity UUID. Он включается
только с существующим opt-in role probe и непустым проверенным набором целей.
Наблюдение выполняется после NPC AddedSystem; записываются ADD/REMOVE, нативная
причина, профиль/роль/Ref, world thread и отфильтрованный путь вызова.
Никаких component/role/authority записей, удержания секций или принудительного unload нет.

Для каждого субъекта зафиксированы:

1. ADD / LOAD через EntitySectionLoadingSystem после restart.
2. REMOVE / UNLOAD с SectionUnloadingSystem в пути вызова без игроков и без
   команды удаления, смены роли или принудительной выгрузки в этом промежутке.
3. Обычный status **без load**: fixture_not_loaded, активный UUID lookup отсутствует.
4. Повторный ADD / LOAD через EntitySectionLoadingSystem, тот же UUID и равный dump.

RoleChangeSystem тоже использует UNLOAD/LOAD; эти события имеют другой путь вызова
и не засчитываются как естественная выгрузка. Все события и команды подтверждены
в WorldThread/storeThread=true. Ref/index могут переиспользоваться и не являются
постоянной идентичностью. Исчезновение из клиентского радиуса не использовалось
как свидетельство; debugger-инструменты в этой сессии были недоступны.

## Воспроизведение

Собрать `./gradlew verifyDevelopment`. Подготовить отдельную копию технического
мира с существующей секцией и Frozen fixture; включить IsUnloadingChunks=true,
выключить естественные спавнеры и не подключать игроков. Не включать forcetick.
Запустить 0.7.7 с `genesis.compatibilityRoleProbe=true`, точным
`genesis.compatibilityWorldId` и тремя уникальными entity properties из
[протокола профилей](stage-0-v07-species-probes.md). Создание fixture выключить
после подготовки. Для каждого профиля использовать его console command:

```text
genesisroleprobe load --world <lab-world> --sectionX <X> --sectionY <Y> --sectionZ <Z> --then <action>
genesiswolfblackprobe load --world <lab-world> --sectionX <X> --sectionY <Y> --sectionZ <Z> --then <action>
genesiswolfwhiteprobe load --world <lab-world> --sectionX <X> --sectionY <Y> --sectionZ <Z> --then <action>
entity dump --entity <profile-uuid> --world <lab-world>
```

Последовательность: status/dump baseline → begin/dump armed → enter → дождаться
ADD LOAD нужной alias → verify/dump entered → `world save --world <lab-world>
--confirm` и дождаться Finished saving world → stop/start → verify/dump restarted.
Дождаться native section UNLOAD всех трёх, вызвать status без load для каждого,
затем load/verify/dump reloaded. Далее return → дождаться исходной роли →
verify/dump returned → finish/dump final → admission/dump → save/stop/start →
status/dump cleanrestart. Каждый dump должен быть после своего свежего запроса;
`not found` запрещает использовать предыдущий снимок из журнала.

Критерии равенства: entered=restarted=reloaded; armed=returned;
baseline=final=afteradmission=cleanrestart. Marker сравнивается целиком и отсутствует
в baseline/final/cleanrestart. Идентичность UUID проверяется во всех снимках.
Дамп не накатывать обратно. Подробные журналы, scope, снимки и машинный audit
сохранены локально в игнорируемом `run/genesis-lifecycle-077-lab/`.

Остаются открытыми настоящий Player/клиент, источники vanilla wild/внешних прав,
полные subject/permission revisions, активные damage/death/failures, unload во время
контакта и crash/lease/outbox/reconciliation. Native Ready не выдан, bare native store
NOT_QUALIFIED. Нормальный restart сериализованных NPC не доказывает транзакционность
сохранений Genesis. Ближайшие проверки — в [техническом бэклоге](technical-backlog.md).
