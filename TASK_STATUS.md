# ProLes — статус выполнения TASKS.txt

Последнее обновление: 2026-12-02

## Правила

- Рабочая ветка: `main`.
- Источник требований: `TASKS.txt`.
- Изменения поставляются тремя функциональными пакетами.
- WEB и сервер локально не запускать.
- Тестирование и production build выполняются владельцем проекта.
- После каждого пакета обновлять этот файл.
- Не считать наличие таблицы или DTO завершённой пользовательской функцией.
- `PlatformRoutes.kt` пока не разделять.

## Уже имеется в main

- SQL-миграция подпроектов, ТНПА, чековых категорий, командировок,
  payroll-баланса, директорских расходов и схемы PRO-Chat.
- CRUD подпроектов.
- Серверные маршруты ТНПА.
- UI подпроектов и ТНПА в карточке проекта.
- Серверная группировка часов.
- Базовые штрафы payroll.
- Таблица и API просмотра баланса сотрудника.
- Поля начала, окончания и статуса командировки.
- Серверная поддержка чеков билетов.

## Пакет P1 — WEB stabilization and visible fixes

- [x] Исправить синтаксис и дубли ExpensesPage.
- [x] Завершить WITH_RECEIPT / WITHOUT_RECEIPT.
- [x] Открывать чеки в новой вкладке.
- [x] Группировать часы сотрудника по проектам с раскрытием записей.
- [x] Перестроить Management по TASKS.txt.
- [x] Добавить отдельные даты командировки.
- [x] Разрешить командировку без проекта.
- [x] Запрашивать дату при завершении командировки.
- [x] Выбирать подпроект командировки.
- [ ] Подтвердить production build владельцем.

Статус:  COMPLETE

## Пакет P2 — payroll, subprojects, director expenses

### P2.1 — payroll и баланс

- [x] Исправить объявление payrollStatusTransitions.
- [x] Сохранять штраф в salary_records.
- [x] Добавить ручное удержание при расчёте.
- [x] Добавить погашение удержания.
- [x] Добавить API баланса и истории транзакций.
- [x] Сделать повторный расчёт идемпотентным.
- [x] Показать штраф, удержание, погашение и баланс в WEB.
- [x] Группировать часы payroll по проектам с раскрытием записей.
- [ ] Подтвердить WEB и SERVER build владельцем.
- 
### P2.2 — подпроекты и director

- [x] Добавить подпроект в salary component.
- [x] Добавить подпроект в табель.
- [x] Добавить подпроект в билеты.
- [x] Завершить защищённое скачивание билетов и чеков.
- [ ] Подтвердить WEB и SERVER build владельцем.

### P2.3 — расходы учредителей

- [x] Скрыть табель для director в навигации и Management.
- [x] Запретить director маршруты /timesheet и /hours-calendar.
- [x] Добавить /director-expenses.
- [x] Принудительно создавать там только DIRECTOR-расходы.
- [x] Добавить фильтр «Скрыть учредителей».
- [x] Уведомлять других директоров в WEB, FCM и Telegram.
- [x] Исправить расходы без проекта на сервере.
- [ ] Подтвердить сценарии владельцем.

Статус: CODE COMPLETE / BUILD PENDING

## Пакет P3 — costs, Android, PRO-Chat

### P3.1 — себестоимость

- [x] Добавить WEB новой себестоимости.
- [x] Добавить GET /project-costs/paid-salaries.
- [x] Добавить PaidSalaryCostDto и импорт SalaryRecordsTable.
- [x] Исправить nullable-проверку периода.
- [x] Распределять зарплату по месяцам, проектам и подпроектам пропорционально часам.
- [x] Использовать taxInclusiveCost.
- [x] Оставить часы ТО, зарплату, налоги, реализацию и итог.
- [x] Удалить продажи, маржу, материалы, транспорт, кредит и менеджера из WEB.
- [x] Обновить XLSX-экспорт.
- [ ] Подтвердить WEB и SERVER build владельцем.

Статус: CODE COMPLETE / BUILD PENDING

### P3.2 — Android без сжатия

- [x] Проверить пути камеры, Photo Picker, GetContent и вложений.
- [x] Подтвердить отсутствие Bitmap resize и JPEG recompress в загрузке чеков.
- [x] Убрать подмену исходного MIME-типа на image/jpeg в legacy wrapper.
- [x] Читать оригинал вне UI-потока.
- [x] Сохранять исходное имя content URI.
- [x] Передавать исходные байты выбранного файла.
- [ ] Подтвердить Android build владельцем.

Статус: CODE COMPLETE / ANDROID BUILD PENDING

### P3.3 — PRO-Chat

#### P3.3A — серверное ядро

- [x] Исправить Exposed-модель участников диалога.
- [x] Добавить API сотрудников и личных диалогов.
- [x] Добавить API сообщений.
- [x] Добавить cursor pagination.
- [x] Добавить отметку прочтения и unreadCount.
- [x] Добавить AES-GCM-шифрование текста на сервере.
- [ ] Зарегистрировать chatRoutes — PATCH ISSUED.
- [ ] Исправить SQL-строки Application.kt — PATCH ISSUED.
- [ ] Исправить права director на сервере — PATCH ISSUED.
- [ ] Подтвердить SERVER build владельцем.

#### P3.3B — файлы и WEB

- [ ] Добавить потоковые вложения до 100 MiB — PATCH ISSUED.
- [ ] Добавить AES-GCM-шифрование файлов — PATCH ISSUED.
- [ ] Добавить защищённое скачивание вложений — PATCH ISSUED.
- [ ] Реализовать WEB-интерфейс — PATCH ISSUED.
- [ ] Добавить PRO-Chat в навигацию — PATCH ISSUED.
- [x] Добавить WebSocket realtime — PATCH APPLIED / BUILD PENDING.
- [ ] Подтвердить WEB и SERVER build владельцем.

Статус: CODE COMPLETE / WEB AND SERVER BUILD PENDING

## Финальная проверка владельцем

- [ ] WEB TypeScript build.
- [ ] SERVER build.
- [ ] Применение миграции на резервной копии.
- [ ] Основные сценарии WEB.
- [ ] Android build.
- [ ] Файлы до предельных размеров.
- [ ] Payroll и повторный расчёт.
- [ ] Создание и редактирование salary component с подпроектом.
- [ ] Создание и редактирование записи табеля с подпроектом.
- [ ] Загрузка билета с подпроектом и чеком.
- [ ] Авторизованное скачивание билета и чека.
- [ ] Director не видит и не открывает /timesheet.
- [ ] Director не видит и не открывает /hours-calendar.
- [ ] /director-expenses недоступен другим ролям.
- [ ] Новый расход на /director-expenses получает expenseScope=DIRECTOR.
- [ ] Расход без проекта создаётся и отображается.
- [ ] Остальные директора получают WEB/Telegram-уведомление.
- [ ] Фильтр «Скрыть учредителей» убирает DIRECTOR-расходы.
- [ ] Себестоимость не показывает продажи, маржу, материалы, транспорт, кредит и менеджера.
- [ ] Зарплата распределяется между проектами пропорционально часам.
- [ ] Подпроекты отображаются отдельными строками.
- [ ] Себестоимость использует taxInclusiveCost утверждённых/оплаченных записей.
- [ ] XLSX содержит только новую структуру себестоимости.
- [ ] SERVER: ProjectCostRoutes компилируется с PaidSalaryCostDto и SalaryRecordsTable.
- [ ] Квартальная себестоимость распределяет зарплату отдельно по каждому месяцу.
- [ ] Android отправляет PNG/WebP/HEIC без объявления файла как JPEG.
- [ ] Размер и контрольная сумма загруженного Android-файла совпадают с оригиналом.
- [ ] Чтение большого фото не блокирует интерфейс Android.
- [ ] CHAT_ENCRYPTION_KEY установлен и не меняется между перезапусками.
- [ ] Повторный POST с одинаковым clientMessageId не создаёт дубль.
- [ ] Пользователь не читает чужой диалог по прямому UUID.
- [ ] Cursor pagination не повторяет сообщения.
- [ ] unreadCount сбрасывается после /read.
- [ ] PRO-Chat отображается в основной навигации.
- [ ] Можно создать личный диалог и отправить сообщение.
- [ ] Файл до 100 MiB загружается и скачивается.
- [ ] Посторонний пользователь не скачивает вложение чужого диалога.
- [ ] Размер и SHA-256 расшифрованного файла совпадают с оригиналом.
- [ ] Повторный clientMessageId не создаёт второй файл.
- [ ] Предыдущие сообщения загружаются без пропусков.

## RBAC completion and employee lifecycle — 2026-12-02

- [x] Add dedicated RBAC permissions for incomes and personal timesheet.
- [x] Replace the personal-timesheet login exception with a user-level permission grant.
- [x] Remove the unused role-allow-list session helper.
- [x] Route income permissions and finance notifications through RBAC.
- [x] Route director-expense scope changes through the director-expenses permission.
- [x] Route ticket receipt finance notifications through the ticket-management permission.
- [x] Exclude inactive employees from new notification deliveries.
- [x] Add persistent users.is_active state and migrate existing users as active.
- [x] Reject login and invalidate existing sessions for inactive employees.
- [x] Add dismiss/restore endpoints without deleting historical or linked records.
- [x] Add employee status filters and Dismiss/Restore actions in WEB.
- [ ] Owner verification: WEB and SERVER build and role-matrix scenarios.

Status: CODE COMPLETE / BUILD PENDING

- [x] Apply role-free permission checks to the WEB management, trip, expenses, payroll and timesheet screens.
- [x] Enforce CHAT permission for REST and WebSocket requests; preserve Chat access for standard roles.
- [x] Disconnect active chat sockets when an employee is dismissed.
- [x] Exclude dismissed employees from the Chat user picker and new direct conversations.
- [ ] Owner verification: WEB/SERVER build, access matrix, dismissal and restore flows.

