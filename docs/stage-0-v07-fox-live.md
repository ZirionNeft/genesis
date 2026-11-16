# 0A: идентичность тестовой Fox на 0.7.4

**PASS 25.10.2026 в указанных границах; 0A IN_PROGRESS, D13 OPEN.**

Два клиентских `/genesiscompat`, plugin log и серверный dump подтвердили одинаковые
world/entity UUID, lookup=true, Fox/Fox. После штатного stop/start и входа игрока
сохранились UUID, Model, NPC, Transform и Frozen; Ref сменился. Чтение выполнялось
в WorldThread, storeThread=true. Повторного spawn не было.

Цель создана командой и содержит Frozen: это не доказательство естественного
происхождения, свободного controller/owner или обычной работы AI. Reserved=false
не даёт права принятия. Ранний `Target not found` до загрузки чанка не означает
потерю сущности. WildCandidateRecord, геном и запись Genesis не создавались.

Отдельные результаты: [lifecycle](stage-0-v07-lifecycle-probe.md),
[marker/restart](stage-0-v07-batch-probe.md), [матрица видов](stage-0-v07-species-probes.md).
Штатный restart ECS не является crash recovery или приёмкой store Genesis.
