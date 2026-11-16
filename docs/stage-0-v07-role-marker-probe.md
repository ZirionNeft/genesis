# 0A: другая роль и собственный диагностический компонент

Дата: **25.10.2026**. **0A IN_PROGRESS, D13 OPEN**.
**Технический цикл Fox → Genesis_CompatibilityFox → Fox с сохранением marker
и равенством финального сериализованного снимка: PASS 25.10.2026.**
Сохранение marker через restart/UNLOAD/LOAD — в [общем протоколе](stage-0-v07-batch-probe.md).
Marker не предоставляет права принятия: [admission](stage-0-v07-adoption-preflight.md).

## Границы эксперимента

Цель — командно созданная Frozen Fox с явно закреплёнными world/entity UUID.
Контроллер/владение/игровой допуск остаются UNVERIFIED; геном, кандидат,
питомец и первооткрытие не создаются. Свой marker не означает ownership.

Новая **техническая** Hytale-роль `Genesis_CompatibilityFox` — Variant с Reference
`Fox` и пустым Modify. Это другой зарегистрированный Role ID с унаследованными
параметрами/AI/моделью. Новые модели/текстуры/анимации не создавались.
Переход с другим поведением/rig и полноценное принятие Genesis этим не проверяются.
Это AI Role ID Hytale, не одна из семи игровых ролей Genesis этапа 2D.
Вызов `requestRoleChange(..., changeAppearance=false)` сохраняет существующую
модель, масштаб и attachments. Роль меняется через штатную очередь движка.

## Компонент и команды

[RoleProbeMarker](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleProbeMarker.java)
зарегистрирован через plugin entity store registry под ID
`genesis:compatibility_probe_v1`. Diagnostic schema 1 не относится к geneSchema v1.
Codec регистрируется и с выключенными действиями для чтения оставшегося marker.
Ничего автоматически на NPC не добавляется.

Активный marker содержит operation UUID, world/entity UUID и точную строку
исходного сериализованного BSON JSON (не более 128 KiB). Clone/codec сохраняют
снимок; неизвестные компоненты в нём не выбрасываются.
[RoleProbeSnapshot](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleProbeSnapshot.java)
сравнивает весь сериализованный документ, исключая только наш marker в текущем
снимке. Это **сравнение**, не механизм перезаписи чужих компонентов или отката AI.
Snapshot payload не отправляется игроку и не печатается в обычный status log.

Изменяющая команда включается отдельно от read-only `/genesiscompat`:

```sh
./gradlew runServer -PgenesisCompatibilityProbe=true \
  -PgenesisCompatibilityRoleProbe=true \
  -PgenesisCompatibilityWorldId=<fixture-world-uuid> \
  -PgenesisCompatibilityEntityId=<fixture-entity-uuid> \
  -PhytaleAssets="/absolute/path/to/Assets.zip" --console=plain
```

Без валидных явно заданных UUID команда не регистрируется. Право:
`genesis.prototype.compatibility.role`; допускается только ConsoleSender.INSTANCE,
callback выполняется через AbstractWorldCommand в потоке нужного мира.
В каждом вызове выполняется свежий UUID lookup. Нужны NPC/Dirty/Frozen,
существующий UUID, незарезервированная сущность; смена роли проверяет pending.
Начало требует Fox и согласованных persistent/runtime model ID Fox.
Эти проверки ограничивают dev-субъект; отсутствие reservation не доказывает owner.

| Команда в консоли | Действие / отказ |
| --- | --- |
| `genesisroleprobe status --world default` | Читает текущую роль/operation, ничего не добавляет |
| `genesisroleprobe begin --world default` | Снимает сериализованный baseline, добавляет только свой marker, markDirty |
| `genesisroleprobe enter --world default` | Ставит Fox → Genesis_CompatibilityFox в очередь |
| `genesisroleprobe return --world default` | Ставит Genesis_CompatibilityFox → Fox в очередь |
| `genesisroleprobe finish --world default` | В Fox сравнивает весь снимок; при равенстве удаляет свой marker и markDirty |
| `genesisroleprobe verify --world default` | Сравнивает baseline, разрешая только соответствующее значение NPC.RoleName |
| `genesisroleprobe admission --world default` | Читает только NPC-блокеры допуска; marker не даёт прав, ресурсы/контроллер не меняются |
| `genesisroleprobe load --world default --sectionX X --sectionY Y --sectionZ Z --then verify` | Загружает существующую 3D-секцию и выполняет проверку в том же callback мира; другие допустимые действия — в общем протоколе |

`queued` не означает commit: завершение подтверждать последующим status/dump и
runtime-наблюдением. При расхождении finish оставляет marker/снимок и сообщает
ключи изменившихся компонентов. Другие компоненты не перезаписываются.
При проблеме нельзя создавать замену NPC или объявлять полный rollback.
После restart собственная сериализованная диагностика остаётся читаемой,
но её crash recovery в этом пакете не принимается.

## Codec default

Native `BuilderCodec.validateDefaults` вызывается при регистрации компонента.
Полностью пустой marker допускается как неактивный default и не соответствует
fixture scope. Частичные данные, неизвестная schema и неверный UUID snapshot
отклоняются. Это проверено настоящим codec, а не обходом native validation.

## Результат и проверка

**25.10.2026, 0.7.4: PASS.** Frozen Fox прошла source → alias → source на том же
NPC/UUID; старые Ref невалидны. Marker/operation/точный snapshot сохранены;
после finish весь сериализованный документ равен baseline, свой marker удалён.
Callback — WorldThread, storeThread=true. Проверки codec/clone/defaults и отказов
malformed/cross-entity/recursive/oversized payload выполнены в JUnit.
Persist/reload marker подтверждён [общим сценарием](stage-0-v07-batch-probe.md).
Сравнение основано на полном документе, а не checksum.

## Что не закрыто

- Новый rig/другая модель и другое поведение AI; alias наследует Fox без Modify.
- Полный snapshot/rollback несериализованного AI, таймеров, messaging; аварийный
  отказ add и восстановление после crash. Команда сравнивает данные, не лечит их
  перезаписью чужих компонентов.
- Persist/reload собственного marker первоначальным циклом не проверялся;
  позднее закрыт [общим сценарием](stage-0-v07-batch-probe.md) 25.10.2026.
- Владение/primaryController, допуск живого NPC, конфликт с другим модом,
  игровые приручение/анализ/сохранения Genesis, остальные виды.

0A/D13 остаются открыты. Прохождение одной технической Variant-роли
не даёт права включать вид или объявлять безопасным произвольный takeover.
