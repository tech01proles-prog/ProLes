interface TimesheetSummaryProps {
  totalHours: number;
  plannedHours: number;
  workDays: number;
  projectCount: number;
}

function formatHours(value: number) {
  return new Intl.NumberFormat('ru-RU', {
    maximumFractionDigits: 1,
  }).format(value);
}

const SUMMARY_ITEMS = [
  { label: 'Отработано', key: 'totalHours', suffix: 'ч', icon: '◷', tone: 'indigo' },
  { label: 'План', key: 'plannedHours', suffix: 'ч', icon: '✓', tone: 'emerald' },
  { label: 'Рабочие дни', key: 'workDays', suffix: '', icon: '□', tone: 'slate' },
  { label: 'Проекты', key: 'projectCount', suffix: '', icon: '◇', tone: 'rose' },
] as const;

const ICON_TONES = {
  indigo: 'bg-indigo-50 text-indigo-600 dark:bg-indigo-950/50 dark:text-indigo-300',
  emerald: 'bg-emerald-50 text-emerald-600 dark:bg-emerald-950/50 dark:text-emerald-300',
  slate: 'bg-slate-100 text-slate-600 dark:bg-slate-800 dark:text-slate-300',
  rose: 'bg-rose-50 text-rose-600 dark:bg-rose-950/50 dark:text-rose-300',
} as const;

export function TimesheetSummary({
  totalHours,
  plannedHours,
  workDays,
  projectCount,
}: TimesheetSummaryProps) {
  const values = { totalHours, plannedHours, workDays, projectCount };

  return (
    <div className="grid grid-cols-2 gap-2 xl:grid-cols-4">
      {SUMMARY_ITEMS.map((item) => (
        <article
          key={item.key}
          className="flex min-h-[68px] items-center justify-between gap-2 rounded-xl border border-slate-200 bg-white px-3 py-2 shadow-sm dark:border-slate-800 dark:bg-slate-900"
        >
          <div className="min-w-0">
            <p className="text-sm font-semibold leading-tight text-slate-600 dark:text-slate-300">
              {item.label}
            </p>
            <div className="mt-1 text-xl font-bold leading-none tracking-tight text-slate-950 dark:text-white">
              {formatHours(values[item.key])}{item.suffix ? ` ${item.suffix}` : ''}
            </div>
          </div>
          <span
            aria-hidden="true"
            className={`flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-sm font-bold ${ICON_TONES[item.tone]}`}
          >
            {item.icon}
          </span>
        </article>
      ))}
    </div>
  );
}
