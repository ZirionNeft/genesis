# Hytale 0.8.1 — хотфикс Update 8

[Официальный ченджлог](https://hytale.com/news/2026/12/hotfixes-update-8) от
10.12.2026: старые подзорные трубы снова работают, циклические частицы меньше
мерцают и требуют меньше CPU вне кадра. При заполненном лимите частиц
клиент пропускает дальние разовые эффекты сервера, вместо того чтобы
показывать их с опозданием. Это касается видимости косметических частиц
Genesis в насыщенной сцене; контракт жестов и результат хода не меняются.

- **Сервер 0.8.1**, revision `9f0ea13d5f0530fc6f3684cda6e2165195d4471a`,
  SHA-256 `795f2dd3b8d205e46e361f9c6791a498b2454614d71efaeceaca31c4a34a9aa0`.
  JAR из Launcher совпадает с
  [артефактом Maven](https://maven.hytale.com/release/com/hypixel/hytale/Server/0.8.1/Server-0.8.1.jar).
- **Assets.zip** из той же установки, 4 021 458 469 байт, SHA-256
  `ddc932dca5266b751e0a2d1f4e4414e0c48c9a546a78e93923e0f3cd81ef2c02`.
- Из записей серверного JAR побайтово отличаются только `META-INF/MANIFEST.MF`
  и `sentry-debug-meta.properties`; классы, в том числе проверяемые Genesis,
  совпадают с [0.8.0](hytale-0.8.0.md). Роли Fox, Wolf_Black, Wolf_White,
  `Template_Predator`, модели трёх видов и `Player.blockymodel` совпадают.
  Целевая версия и проверки хеша всего JAR переведены на 0.8.1. Лабораторные
  чекпойнты с предыдущим хешем не проходят строгую проверку.

## Проверки

- 11.12.2026 · сборка 0.8.1, Java 25 · PASS: `./gradlew verifyDevelopment`,
  точный `ServerVersion: =0.8.1` в JAR и упаковка обоих Mid-клипов Pet.
  [Аудитор ассетов](../tools/audit_hytale_v07_assets.py) завершился успешно
  с `--expected-server-version 0.8.1` на паре из Launcher.
- 11.12.2026 · локальный сервер 0.8.1 · PASS: Genesis загрузился, нативная
  область контроля `READY`; выделенный мир `petpreview` открыт с
  `IndexedStorage`, `/auth status` подтвердил авторизацию.
  [Визуальная приёмка Pet на `lifecycle077`](technical-backlog.md#жест-поглаживания-pet).
