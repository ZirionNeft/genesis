# Переход на Hytale 0.7.4

Исторический результат. Текущая цель — [Hytale 0.7.7](hytale-0.7.7.md);
утверждения о версиях и проверках ниже относятся к прежнему переходу.

Дата: **25.10.2026**. Цель проекта — ровно **Hytale Release 0.7.4**,
Genesis `0.1.0-SNAPSHOT`, Java 25. GDD и нормативные JSON не менялись.
**Сборка, серверный запуск и двойной осмотр одной тестовой Fox PASS;
штатный restart той же Fox с сохранением UUID PASS 25.10.2026.**
Прежняя клиентская приёмка D01 на 0.7.2 сохраняется в своих границах.

## Источники и артефакты

- [Официальная документация](https://docs.hytale.com/) указывает Release 0.7.4.
- [Официальный Maven](https://maven.hytale.com/release/com/hypixel/hytale/Server/maven-metadata.xml):
  25.10 `latest`/`release` = `0.7.4`; POM и JAR получены через release repository.
  Для прямого чтения metadata использован User-Agent `Gradle/9.6.0`:
  запрос Python без него вернул HTTP 403, что не означает отсутствие версии.
- [Хотфиксы Update 7](https://hytale.com/news/2026/10/hotfixes-update-7) при проверке
  содержали разделы до 0.7.3 включительно. Отдельного описания изменений 0.7.4
  там не было; назначение патча здесь не выводится из номера версии.

Установленный Launcher JAR после патча совпал с Maven побайтово:

| Поле | Значение |
| --- | --- |
| Implementation-Version | `0.7.4` |
| Revision | `c9581a289f4af6bf3d67755b98a7a9d615548593` |
| Java-Version / Build-Jdk-Spec | `25` |
| SHA-256 JAR | `23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79` |
| Локальный Assets.zip | 3 943 767 842 байта, из обновлённой release-установки |

Корневой manifest Assets.zip содержит только Group/Name, без номера версии.
Поэтому версия пары определяется обновлённой установкой, а не выдуманным полем
архива. Полный hash Assets.zip не вычислялся; отдельные ресурсы хешируются ниже.

## Проверенный API и ассеты

Все **82 выбранных `.class`** побайтово совпали между 0.7.2 и 0.7.4.
Выборка покрывает Hytale imports Java-исходников/тестов на момент перехода и отдельно
исследованные классы 0A/анатомии с вложенными классами. Полный список и хеши:
[машинный отчёт](hytale-0.7.4-api-comparison.json).

В частности, совпали UUIDComponent/WorldConfig/World/EntityStore/Store,
RoleChangeSystem/NPCEntity/Role, AbstractPlayerCommand/TargetUtil,
IResourceStorage/DiskResourceStorageProvider, EntityModule, модели/attachments,
BasicCustomUIPage, AnimationUtils и PlayerInteractEvent. Это позволяет сохранить
выводы [статического аудита 0A](stage-0-v07-api-audit.md) для исследованных путей:
Ref не постоянный ключ, смена роли использует UNLOAD/LOAD, bare native пока
NOT_QUALIFIED. Совпадение не доказывает совместимость всего API/протокола,
реальные потоки событий, ownership, durability или поведение клиента.

[Новый инвентарь](stage-0-v07-vanilla-inventory-0.7.4.json) повторно нашёл
12 видов / 16 кандидатов Role ID. Весь массив `species` совпал с отчётом 0.7.2:
пути, хеши выбранных role/model/непосредственных model/texture файлов и сведения
о непосредственно объявленных клипах не изменились. Содержимое файлов анимаций,
наследованные модели и исполнение NPC DSL этим сравнением не проверяются.
Все runtime eligibility/adoption/rig по-прежнему UNVERIFIED.

```sh
python3 tools/audit_hytale_v07_assets.py \
  --assets /absolute/path/to/Assets.zip \
  --server-jar /absolute/path/to/HytaleServer.jar \
  --expected-server-version 0.7.4 \
  --output docs/stage-0-v07-vanilla-inventory-0.7.4.json
```

Для воспроизведения этого отчёта нужен явный `--expected-server-version 0.7.4`;
текущий default скрипта — 0.7.7. Для отчёта 0.7.2 нужны соответствующие прежние
входы и expected version. Проверка не является runtime allowlist.

## Проверенное состояние и границы

`hytaleVersion=0.7.4` в `gradle.properties` задаёт compileOnly/test/runtime
и точный `ServerVersion: =0.7.4`. Native manifest codec проверяет отказ соседним
версиям. Сборка/упаковка, bootstrap/pack, auth/help проверены 25.10.2026.

Для Frozen Fox/обоих wolf fixture подтверждены UUID/marker, alias-role cycle,
штатный restart и естественный UNLOAD/LOAD: [матрица](stage-0-v07-species-probes.md).
[Checkpoint schema 12](stage-0-v07-action-queues.md) покрывает выбранную память AI
в изолированной лаборатории, не полный rollback. 15.11.2026 также принят ограниченный [active контакт/reset](stage-0-v08-active-contact-reset.md)
трёх профилей на том же NPC с проверкой текущих данных и двух каналов эффектов;
реальный Player/Native Ready ещё TODO. Последние dev-проверки — в [техническом бэклоге](technical-backlog.md).

D01 остаётся клиентским свидетельством 0.7.2. Клиент/новые rig/возрастные ассеты,
игровое принятие/освобождение, права/внешние controller и durable store ещё
не приняты. Совпадение выбранных классов не сертифицирует весь API/клиент.
