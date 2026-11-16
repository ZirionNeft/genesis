# 0A: lifecycle и перепривязка Fox

Историческое свидетельство 0.7.4. Текущий [повтор на 0.7.7](stage-0-v08-lifecycle-077.md)
охватывает Fox, Wolf_Black и Wolf_White, включая сохранность данных и очистку на диске.

**PASS 25.10.2026 на 0.7.4 для одной тестовой Frozen Fox; D13 OPEN.**

Debugger/logpoints и серверные dumps подтвердили:

- EntitySection LOAD после загрузки нужной секции.
- Fox → Fox через RoleChangeSystem: UNLOAD/LOAD, тот же NPC UUID,
  oldRefValid=false, равенство всех сериализованных компонентов до/после.
- Естественный UNLOAD через ChunkUnloadingSystem/EntitySection после выхода
  игрока: активный lookup исчезает. После повторного входа — LOAD той же особи,
  lookup=true, прежние world/entity UUID, Fox/Fox и полный serialized baseline.
- Callback выполнялся в WorldThread, storeThread=true.

Успешный `chunk load` колонки сам по себе не доказывает активацию NPC:
необходимы LOAD конкретной EntitySection и проверка UUID lookup.
Ref/индекс не являются постоянной идентичностью и могут переиспользоваться.

Метод: сравнение native dumps по UUID до/после, logpoints причин LOAD/UNLOAD
и проверка контекста потока; принудительная выгрузка/генерация не использовались.
Полное runtime-состояние AI не выводится из сериализованного равенства.
Это не crash recovery, игровой takeover или приёмка store.
[Общий протокол](stage-0-v07-batch-probe.md) и
[матрица видов](stage-0-v07-species-probes.md) содержат воспроизведение и границы.
