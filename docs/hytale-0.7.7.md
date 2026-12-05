# Переход с Hytale 0.7.4 на 0.7.7

**DONE 16.11.2026: сборка, native guards, серверная загрузка и ограниченный
контакт/reset и Frozen restart/unload/load Fox/обоих Wolf на 0.7.7.** Текущая цель — ровно Release **0.7.7**,
Genesis `0.1.0-SNAPSHOT`, JDK 25. Клиентская приёмка и полный игровой допуск не выданы.
GDD/нормативные JSON, генетические версии, GEN1 и алгоритмы replay не менялись.

## Официальные источники и отсутствие отдельных патчноутов

- [Maven metadata](https://maven.hytale.com/release/com/hypixel/hytale/Server/maven-metadata.xml):
  latest/release = 0.7.7. JAR 0.7.5, 0.7.6 и 0.7.7 скачаны из официального
  release repository; User-Agent `Gradle/9.6.0` (анонимный Python UA может получать 403).
- [Документация](https://docs.hytale.com/) и [Java API](https://docs.hytale.com/api/)
  указывают Release 0.7.7.
- [Hotfixes Update 7](https://hytale.com/news/2026/10/hotfixes-update-7) при проверке
  содержат только разделы 0.7.1–0.7.3. Отдельные официальные описания 0.7.4–0.7.7
  не найдены. [Ноябрьский архив](https://hytale.com/news/archive/2026/11) пуст.
  Поэтому ниже приведены результаты сравнения артефактов, а не придуманные
  bugfix notes. [Modder-facing Update 7](https://hytale.com/news/2026/10/modder-facing-patch-notes-update-7)
  относится к базовому Update 7 и не заменяет changelog этих hotfix-ов.

## Что изменилось в серверном артефакте

[Машинный отчёт](hytale-0.7.7-api-comparison.json) сравнивает SHA-256 содержимого
**каждого файла** четырёх JAR, включая bundled dependencies. В каждом — 38 647
файлов, из них 38 439 `.class`; directory entries не считаются файлами.

| Переход | Изменённые классы | Другие изменения | Области классов |
| --- | --- | --- | --- |
| 0.7.4 → 0.7.5 | 18 | Manifest и Sentry debug metadata | QUIC/packet/connection handlers, Viewport, команды regeneration/reload worldgen |
| 0.7.5 → 0.7.6 | 24 | Manifest и Sentry debug metadata | Worldgen density/position/context, RespawnPointPage, QuicheListener, ServerManager |
| 0.7.6 → 0.7.7 | 0 | Manifest и Sentry debug metadata | Все class bytes одинаковы |

Добавленных/удалённых файлов нет. Во всех переходах изменённые классы не
пересекаются с явно импортированными Genesis классами; NPC, ECS, inventory/stats,
permissions/PlayerRef, модели/attachments и проверяемая checkpoint-память не менялись.
Это статический вывод по артефактам. Он не доказывает идентичность поведения клиента,
сетевого подключения или всего игрового мира; Genesis всё равно пересобран и запущен.
Чужие исправления по изменённым классам не реконструируются как официальные обещания.

Текущий Maven JAR совпал с установленным Launcher server JAR и Gradle dependency
побайтово:

| Поле | Значение |
| --- | --- |
| Implementation-Version | `0.7.7` |
| Revision | `12fc465604eecca402bbd479aafb423e0a1f0dc9` |
| Java-Version / Build-Jdk-Spec | `25` |
| JAR SHA-256 | `6f87420b524162d27dc7cd734e5575850e5dbf5eb94b659f17d6cac4df932d4d` |
| Assets.zip bytes | `3943840168` |
| Assets.zip SHA-256 | `aabd783e52d736c6d47474926f5383c1e6351850a38879e0267532d10ee23e1e` |

Assets.zip взят из той же обновлённой release-установки. Его корневой manifest
содержит только Group/Name: версия пары не определяется выдуманным полем архива.
[Инвентарь 0.7.7](stage-0-v07-vanilla-inventory-0.7.7.json): 12 видов, 16 Role ID.
Массив species совпал со значением из отчёта 0.7.4: пути/хеши role,
model и непосредственно указанных model/texture, наличие прямых clips совпали.
Старого полного Assets.zip нет для сравнения всего архива; transitive templates,
унаследованные модели, байты анимаций и клиентское воспроизведение этим не принимаются.
Eligibility/adoption всех видов остаются UNVERIFIED.

## Изменения проекта

- `gradle.properties`: 0.7.7 для compileOnly, test и runtime dependency.
  Manifest остаётся точным `ServerVersion: =0.7.7`; соседние версии отклоняются
  штатным native codec, диапазон не расширен. Hytale API не включён в JAR.
- Lab-only NativeTimerCheckpoint разрешает только полный проверенный hash 0.7.7;
  class layout подтверждён сравнением и native access/round-trip тестами.
  Checkpoint с hash 0.7.4 **отклоняется**, автоматической миграции лабораторной
  памяти нет. Это не изменение генома/GEN1 и не новая квалификация native store.
- Asset auditor по умолчанию требует 0.7.7; для исторического отчёта нужна явная
  старая expected version. Старые отчёты и даты свидетельств сохранены.
- README, AGENTS, план и текущие контракты указывают новую цель и границы приёмки.
  Известные/неизвестные provenance, owner, controller и версии прав не переосмыслены:
  неизвестное по-прежнему запрещает контакт.

## Проверено на 0.7.7

`verifyDevelopment` PASS: **626 JUnit / 39 Python валидатора / 25 reference**,
без ошибок и пропусков. Сюда входят build/verifyPluginJar, точный manifest codec,
native checkpoint guards, core/admission/Before, catalog/raw-byte pins и replay.
Отдельного перезапуска RNG или изменения чисел GDD нет.

На отдельном localhost-сервере с копией технического мира и новыми fixture:
загрузка плагина/asset pack/NPC ролей PASS; `auth status` подтвердил offline-режим,
help команды доступен. Для Fox/Wolf_Black/Wolf_White заново выполнены source →
контактная роль → обычный source на **том же** NPC/UUID. Сохранились проверяемые
текущие HP/Oxygen, предметы, modifiers, model/scale/leash и независимый test payload;
свои отложенные эффекты отменены, движение после reset возобновилось.
[Аудитор технического сценария](../tools/audit_contact_reset_probe.py) дал PASS
на всех трёх профилях. Цель внимания — служебный NPC-якорь, игрок не подключался.

Authority для каждого fixture остаётся ADMIN_FIXTURE; свой controller меняется
fixture → contact → fixture, metadata revision 2 → 3 → 4. Owner/внешнее покрытие
неизвестны, read-only admission сохраняет отказ. Registry revision не выдаётся
за полную native subject/permission revision. Runtime plugin JAR равен build JAR;
сервер остановлен штатно. Логи/миры и подробные identity-данные остаются в `run/`.

## Что не переносится автоматически

Клиентская приёмка D01 остаётся на 0.7.2, fault injection — на 0.7.4.
[Frozen alias/marker/restart/unload/load](stage-0-v08-lifecycle-077.md) повторены
на 0.7.7: полный snapshot равен через restart/естественный section unload/load,
marker и operation сохранены; удаление marker проверено дополнительным чтением
с диска. Отдельный read-only lifecycle observer действует только для заданных
world/entity UUID. Активная попытка контакта через unload/crash этим не проверена.
Права реального игрока, межмодовые конфликты, vanilla wild backend, полные версии
subject/permission, активные damage/death/crash и durable store остаются TODO.
Native Ready не выдан, bare native NOT_QUALIFIED; технический reset не включает
виды в игровой taming. Текущая очередь проверок — в [техническом бэклоге](technical-backlog.md).

## Воспроизведение

```sh
./gradlew verifyDevelopment --console=plain
python3 -B tools/audit_hytale_transition.py \
  --server-jar /path/to/Server-0.7.4.jar \
  --server-jar /path/to/Server-0.7.5.jar \
  --server-jar /path/to/Server-0.7.6.jar \
  --server-jar /path/to/Server-0.7.7.jar \
  --output /tmp/hytale-transition.json
python3 -B tools/audit_hytale_v07_assets.py \
  --assets /path/to/Assets.zip --server-jar /path/to/Server-0.7.7.jar \
  --expected-server-version 0.7.7 --output /tmp/hytale-inventory.json
```

Серверный сценарий и его ограничения — в [контакте/reset](stage-0-v08-active-contact-reset.md).
Существующие миры не перезаписывать: стенд использует отдельную копию и scoped console.

## История переходов 0.7.2 → 0.7.4 → 0.7.7

- **0.7.2 (15.10)**: revision `d769dc3d57881261a62858e1394f0e4de9a21eca`, JAR SHA-256
  `23f71f03763422ce7c04df191db49cd0e7d87d43b12baad75c43fdc202410aff`. Урок
  SemverRange: bare `0.7.2` не является допустимым диапазоном — сервер отклонил
  весь манифест до загрузки плагина; корректное значение точной версии `=0.7.2`,
  шаблон манифеста теперь явно добавляет `=`, добавлен тест настоящего
  `PluginManifest.CODEC`. Клиентское свидетельство D01 15.10: пользователь
  подтвердил исправление креплений головы/хвоста `wolf fox grey 1`, смену частей,
  окраса, движение и открытие UI.
- **0.7.4 (25.10)**: revision `c9581a289f4af6bf3d67755b98a7a9d615548593`, JAR SHA-256
  `23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`. Все 82
  исследованных `.class` совпали с 0.7.2 побайтово:
  [машинный отчёт](hytale-0.7.4-api-comparison.json).
- Полные исторические документы переходов — git-история и локальный архив
  (`docs/.local/hytale-0.7.2.md`, `docs/.local/hytale-0.7.4.md`).
