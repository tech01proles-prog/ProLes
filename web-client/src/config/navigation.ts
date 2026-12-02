export type NavigationAction = 'create' | 'view';

export interface NavigationItem {
  to: string;
  label: string;
  shortLabel?: string;
  description: string;
  icon: string;
  permission?: string;
  action?: NavigationAction;
  additionalPermissions?: string[];
  iconGradient?: string;
  section: 'workspace' | 'management';
}

export const NAVIGATION_ITEMS: NavigationItem[] = [
  {
    to: '/',
    iconGradient: 'from-emerald-500 to-green-500',
    label: 'Обзор',
    description: 'Главная панель и рабочая сводка',
    icon: '⌂',
    section: 'workspace',
  },
  {
    to: '/timesheet',
    iconGradient: 'from-cyan-500 to-blue-500',
    label: 'Рабочее время',
    shortLabel: 'Табель',
    description: 'Табель и учёт рабочего времени',
    icon: '◷',
    permission: 'timesheet',
    additionalPermissions: ['personal_timesheet'],
    action: 'view',
    section: 'workspace',
  },
  {
    to: '/trips',
    iconGradient: 'from-violet-500 to-purple-500',
    label: 'Командировки',
    description: 'Поездки, суточные и документы',
    icon: '✈',
    section: 'workspace',
  },
  {
    to: '/expenses',
    iconGradient: 'from-sky-500 to-cyan-500',
    label: 'Финансы',
    description: 'Расходы и доходы проектов',
    icon: '₽',
    section: 'workspace',
  },
  {
    to: '/tickets',
    iconGradient: 'from-orange-500 to-amber-500',
    label: 'Билеты',
    description: 'Билеты и сопроводительные файлы',
    icon: '▣',
    permission: 'tickets',
    action: 'view',
    section: 'workspace',
  },
  {
    to: '/vacations',
    iconGradient: 'from-teal-500 to-cyan-500',
    label: 'Отпуска',
    description: 'Отпуска и отсутствия',
    icon: '☼',
    section: 'workspace',
  },
  {
    to: '/chat',
    iconGradient: 'from-fuchsia-500 to-indigo-500',
    label: 'PRO-Chat',
    description: 'Личные сообщения и файлы',
    icon: '◆',
    permission: 'chat',
    action: 'view',
    section: 'workspace',
  },
  {
    to: '/notifications',
    iconGradient: 'from-amber-500 to-orange-500',
    label: 'Уведомления',
    description: 'События и сообщения системы',
    icon: '◉',
    permission: 'notifications',
    action: 'view',
    section: 'workspace',
  },
  {
    to: '/director-expenses',
    iconGradient: 'from-amber-500 to-orange-500',
    label: 'Расходы учредителей',
    description: 'Личные расходы директоров',
    icon: '₽',
    permission: 'director_expenses',
    action: 'view',
    section: 'management',
  },
  {
    to: '/management',
    iconGradient: 'from-indigo-500 to-violet-500',
    label: 'Управление',
    description: 'Проекты, сотрудники и настройки',
    icon: '◇',
    section: 'management',
  },
];

export interface PageMeta {
  title: string;
  description: string;
  parent?: string;
}

const PAGE_META: Record<string, PageMeta> = {
  '/': {
    title: 'Рабочий стол',
    description: 'Ключевые показатели и быстрые действия',
  },
  '/timesheet': {
    title: 'Рабочее время',
    description: 'Учёт часов по проектам и задачам',
  },
  '/hours-calendar': {
    title: 'Календарь часов',
    description: 'Рабочее время в календарном представлении',
    parent: 'Рабочее время',
  },
  '/trips': {
    title: 'Командировки',
    description: 'Управление поездками и суточными',
  },
  '/expenses': {
    title: 'Финансы',
    description: 'Расходы и доходы по проектам',
  },
  '/director-expenses': {
    title: 'Расходы учредителей',
    description: 'Отдельные расходы директоров',
    parent: 'Управление',
  },
  '/tickets': {
    title: 'Билеты',
    description: 'Документы и транспортные расходы',
  },
  '/vacations': {
    title: 'Отпуска',
    description: 'Заявки на отпуск и история отсутствий',
  },
  '/chat': {
    title: 'PRO-Chat',
    description: 'Личные сообщения и файлы',
  },
  '/notifications': {
    title: 'Уведомления',
    description: 'Системные события и сообщения',
  },
  '/notification-settings': {
    title: 'Настройки уведомлений',
    description: 'Каналы и правила доставки сообщений',
    parent: 'Уведомления',
  },
  '/management': {
    title: 'Управление',
    description: 'Проекты, сотрудники, должности и доступы',
  },
  '/projects': {
    title: 'Проекты',
    description: 'Активные проекты и подпроекты',
    parent: 'Управление',
  },
  '/projects?view=tnpa': {
    title: 'ТНПА',
    description: 'Сертифицированная документация проектов',
    parent: 'Управление',
  },
  '/employees': {
    title: 'Сотрудники',
    description: 'Команда и данные сотрудников',
    parent: 'Управление',
  },
  '/positions': {
    title: 'Должности',
    description: 'Организационная структура',
    parent: 'Управление',
  },
  '/payroll': {
    title: 'Расчёт зарплаты',
    description: 'Начисления, удержания и выплаты',
    parent: 'Управление',
  },
  '/analytics': {
    title: 'Аналитика',
    description: 'Показатели работы компании',
    parent: 'Управление',
  },
  '/cost-calculation': {
    title: 'Себестоимость',
    description: 'Расчёт затрат и рентабельности',
    parent: 'Управление',
  },
  '/employee-stats': {
    title: 'Статистика сотрудников',
    description: 'Показатели рабочего времени команды',
    parent: 'Управление',
  },
  '/admin': {
    title: 'Права доступа',
    description: 'Роли и разрешения пользователей',
    parent: 'Управление',
  },
  '/profile': {
    title: 'Профиль',
    description: 'Личные данные и настройки аккаунта',
  },
};

export function getPageMeta(pathname: string): PageMeta {
  const cleanPath = pathname.split('?')[0];

  if (cleanPath.startsWith('/projects/')) {
    return {
      title: 'Карточка проекта',
      description: 'Данные, участники и документы проекта',
      parent: 'Проекты',
    };
  }

  return PAGE_META[pathname] ?? PAGE_META[cleanPath] ?? {
    title: 'ProLes',
    description: 'Корпоративная информационная система',
  };
}