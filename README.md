# Genesis

Мод для **Hytale 0.8.0**, Java 25. Разработчик — **Zirion**, издатель — **if-else.dev**.

Цель — [GDD v0.8 (RU)](specs/Genesis_GDD_RU_v0.8.md) и нормативные JSON рядом
с ним. Реализованы серверный плагин/asset pack, чистый Core v0.7, config/loader,
GEN1, знания/паспорт и [SQLite ledger](docs/stage-2a-sqlite-ledger.md) с
CAS/журналом/outbox: [кандидат и сессия приручения](docs/stage-2a-candidate-taming-storage.md)
сохраняются и восстанавливаются после перезапуска процесса,
[resume ACTIVE](docs/stage-2a-taming-resume.md) заново проверяет права, а
[повторная попытка после прерывания](docs/stage-2a-taming-retry.md) сохраняет
доверие и те же seed/геном. Для нового хранилища `auto` выбирает native; перенос
существующей базы — офлайн-мигратор
([подробности](docs/stage-2a-storage-bootstrap.md)). Генетический результат ещё
не подключён к игровым приручению, Искрам, росту или сохранениям; игровой
coordinator и возобновление контакта ещё не подключены.

Текущее состояние работ — [игровой план](docs/implementation-plan.md) и
[технический бэклог](docs/technical-backlog.md), контракты v0.8 — в
[сверке](docs/gdd-v0.7-reconciliation.md), правила работы — [AGENTS.md](AGENTS.md).
Подробные журналы/дампы хранятся локально в игнорируемых `docs/.local/` и `run/`.

## Сборка

Нужны **JDK 25** и **Python 3.10+** (сборка разворачивает JSON из `specs/`).
Используйте включённый Gradle Wrapper 9.6.0:

```sh
./gradlew clean build
```

Результат: `build/libs/Genesis-0.1.0-SNAPSHOT.jar`. `verifyPluginJar` входит
в `build` и проверяет манифест, ресурсы и отсутствие серверных классов/исходников
Blockbench в JAR. Полная проверка ядра, native codec, каталогов и упаковки:

```sh
./gradlew verifyDevelopment --console=plain
```

Путь к Python можно задать через `-PpythonExecutable=/path/to/python3`.
Проверки включают независимые GEN1/генетические векторы, native guards и
reference-suite v0.8 (`testGddGameplayReference`) на воспроизводимом пакете в build;
автоматизированной приёмки полного игрового цикла пока нет. Последний
зафиксированный результат — в техническом бэклоге. `./gradlew materializeGddCatalogs`
готовит семь JSON в `build/gdd-catalogs/`; редактируйте исходники в `specs/`.

Версии мода и API закреплены в `gradle.properties`. Серверный API загружается
из [официального Maven-репозитория](https://maven.hytale.com/release/com/hypixel/hytale/Server/maven-metadata.xml)
как `compileOnly` и не попадает в JAR мода. SQLite JDBC и native libraries
входят в тот же Genesis JAR вместе с исходными licenses; отдельная установка
драйвера не нужна.

В IntelliJ IDEA выберите JDK 25 для Project SDK и Gradle JVM, затем обновите
Gradle-проект. Для текущего macOS-окружения подходит JBR из установленной IDEA:

```sh
export JAVA_HOME="$HOME/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home"
./gradlew build
```

### Линтер Java

[Профиль PMD](config/pmd/genesis.xml) проверяет основной код и тесты через
`check` и `verifyDevelopment`. Он отмечает сложные методы (когнитивная
сложность от 20), ветвления `if/else` и многострочные циклы без скобок,
лишний код, избыточные полные имена типов и пустые `catch` без пояснения.
Короткие проверки с ранним выходом и простые однострочные циклы допустимы.

Отдельный запуск: `./gradlew pmdMain pmdTest`. В консоли — число замечаний,
детали — в HTML- и XML-отчётах в `build/reports/pmd/`. По умолчанию замечания
не останавливают сборку; `-PlintStrict=true` делает их ошибками проверки.
Компилятор отдельно предупреждает об устаревших API и API, помеченных к удалению.

## Локальный сервер

Получите `Assets.zip` **версии 0.8.0** из обновлённого Hytale Launcher или
официального Downloader. Серверный JAR 0.8.0 Gradle загрузит самостоятельно.
Порядок получения файлов описан в
[официальном Server Manual](https://support.hytale.com/hc/en-us/articles/45326769420827-Hytale-Server-Manual).

```sh
./gradlew runServer -PhytaleAssets="/absolute/path/to/Assets.zip" --console=plain
```

Задача собирает мод, помещает его в `run/mods/Genesis.jar` и запускает сервер
из `run/`, слушая `127.0.0.1:5520` по UDP. Отправка ошибок в Sentry отключена.
Native access для серверных библиотек включён явно.
Конфигурация, логи и сохранения остаются в `run/`, который исключён из Git.
Для авторизации в консоли сервера выполните `/auth login device`.
Подключайтесь клиентом с той же версией игры; остановка сервера — `/stop`.

Для подключения с другого компьютера добавьте `-PhytaleBind=0.0.0.0:5520` к
`runServer`. На другом компьютере укажите локальный IP сервера и порт 5520;
для подключения через интернет пробросьте UDP 5520 на этот IP в роутере
и используйте внешний IP роутера. Оба клиента должны иметь версию 0.8.0.
Без параметра `hytaleBind` сервер по-прежнему слушает только `127.0.0.1:5520`.

[Переход на 0.8.0: проверенные артефакты, изменения API и приёмка](docs/hytale-0.8.0.md).
Для дикого приручения требуется мир с `IndexedStorage`. Новый отдельный мир для
Genesis: `/world add genesis --storage=IndexedStorage`. В 0.8.0 новые выделенные
миры по умолчанию используют RocksDB; на них доступны осмотр и анализ, но
Genesis не начинает дикое приручение.

Для отладки:

```sh
./gradlew runServer -PhytaleAssets="/absolute/path/to/Assets.zip" --debug-jvm --console=plain
```

JVM ожидает подключения отладчика на порту `5005`; в IDEA используйте
Remote JVM Debug. `./gradlew stagePlugin` только подготавливает JAR в `run/mods/`.

Для установки на отдельный сервер скопируйте JAR из `build/libs/` в его `mods/`
и перезапустите сервер. При замене удалите прежний JAR Genesis, чтобы избежать
двух версий одного плагина. На Windows используйте `gradlew.bat`.

## Модели

Этап 0 — технический стенд сменной анатомии Клыкастых. Инструкция запуска,
команды и результаты проверок: [docs/stage-0-anatomy.md](docs/stage-0-anatomy.md).
Каждый самостоятельный объект хранится в отдельном проекте Blockbench
в `art/models/<Name>/Genesis_<Name>.bbmodel`; порядок работы, экспорт и
договорённость о путях: [art/models/README.md](art/models/README.md).

## Тестовый NPC

`Genesis_TestNPC` — демонстрационная Generic-роль: мирный манекен с Idle-анимацией,
без естественного спавна, боя и наград. Создание модели, экспорт, подключение
к игре и команда призыва (`/npc spawn Genesis_TestNPC`, требуется оператор) —
в [art/models/README.md](art/models/README.md). Исходник:
[Genesis_TestNPC.bbmodel](art/models/TestNPC/Genesis_TestNPC.bbmodel),
[превью](art/models/TestNPC/preview.png).

Основа рекомендаций: [официальное руководство по моделям Hytale](https://hytale.com/news/2025/12/an-introduction-to-making-models-for-hytale),
[Hytale Models для Blockbench](https://github.com/JannisX11/blockbench-plugins/blob/master/plugins/hytale_plugin/about.md)
и [текущая документация ModelAsset](https://docs.hytale.com/assets/models/).

Исследованные источники, история проверки API и правила разработки:
[AGENTS.md](AGENTS.md).
