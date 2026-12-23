import { useEffect, useState, type FormEvent } from 'react';

export interface TimesheetProjectOption {
  id: string | number;
  name: string;
}

export interface TimesheetSubprojectOption { id: string | number; projectId: string | number; name: string; }

export interface TimesheetEntryFormValue {
  projectId: string;
  subprojectId: string;
  date: string;
  hours: string;
  description: string;
  country: string;
  workType: 'SHOREMONTAGE' | 'PRODUCTION';
  isRoad: boolean;
}

interface TimesheetEntryFormProps {
  projects: TimesheetProjectOption[];
  subprojects: TimesheetSubprojectOption[];
  initialValue?: Partial<TimesheetEntryFormValue>;
  submitting?: boolean;
  submitLabel?: string;
  onCancel: () => void;
  onSubmit: (value: TimesheetEntryFormValue) => void | Promise<void>;
}

const EMPTY_VALUE: TimesheetEntryFormValue = {
  projectId: '',
  subprojectId: '',
  date: '',
  hours: '',
  description: '',
  country: 'BY',
  workType: 'PRODUCTION',
  isRoad: false,
};

const FIELD_CLASS_NAME = [
  'mt-1.5 w-full rounded-xl border border-slate-200 bg-white px-3.5 py-2.5',
  'text-sm text-slate-950 outline-none transition',
  'placeholder:text-slate-400 focus:border-indigo-500 focus:ring-4 focus:ring-indigo-500/10',
  'dark:border-slate-700 dark:bg-slate-950 dark:text-white',
].join(' ');

const WORK_TYPE_OPTION_CLASS = (selected: boolean) => [
  'min-w-0 rounded-xl border px-2 py-3 text-center text-xs font-semibold transition-colors sm:text-sm',
  'focus-visible:outline-none focus-visible:ring-4 focus-visible:ring-indigo-500/20',
  selected
    ? 'border-indigo-600 bg-indigo-50 text-indigo-700 dark:border-indigo-400 dark:bg-indigo-500/15 dark:text-indigo-200'
    : 'border-slate-200 bg-white text-slate-600 hover:bg-slate-50 dark:border-slate-700 dark:bg-slate-950 dark:text-slate-300 dark:hover:bg-slate-900',
].join(' ');

export function TimesheetEntryForm({
  projects,
  subprojects,
  initialValue,
  submitting = false,
  submitLabel = 'Сохранить запись',
  onCancel,
  onSubmit,
}: TimesheetEntryFormProps) {
  const [value, setValue] = useState<TimesheetEntryFormValue>({
    ...EMPTY_VALUE,
    ...initialValue,
  });
  const [error, setError] = useState('');
  const availableSubprojects = subprojects.filter((subproject) => String(subproject.projectId) === value.projectId);

  useEffect(() => {
    setValue({
      ...EMPTY_VALUE,
      ...initialValue,
    });
    setError('');
  }, [initialValue]);

  const updateField = (
    field: keyof TimesheetEntryFormValue,
    fieldValue: string,
  ) => {
    setValue((current) => ({
      ...current,
      [field]: fieldValue,
    }));
  };

  const handleSubmit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();

    const hours = Number(value.hours.replace(',', '.'));

    if (!value.projectId) {
      setError('Выберите проект.');
      return;
    }

    if (!value.date) {
      setError('Укажите дату.');
      return;
    }

    if (!Number.isFinite(hours) || hours <= 0 || hours > 24) {
      setError('Количество часов должно быть больше 0 и не больше 24.');
      return;
    }

    setError('');

    await onSubmit({
      ...value,
      hours: String(hours),
      description: value.description.trim(),
    });
  };

  return (
    <form id="timesheet-entry-form" onSubmit={handleSubmit}>
      <div className="grid gap-5 sm:grid-cols-2">
        <label className="sm:col-span-2">
          <span className="text-sm font-semibold text-slate-700 dark:text-slate-200">
            Проект
          </span>
          <select
            value={value.projectId}
            onChange={(event) => setValue((current) => ({ ...current, projectId: event.target.value, subprojectId: '' }))}
            className={FIELD_CLASS_NAME}
            disabled={submitting}
          >
            <option value="">Выберите проект</option>
            {projects.map((project) => (
              <option key={project.id} value={String(project.id)}>
                {project.name}
              </option>
            ))}
          </select>
        </label>

        <label className="sm:col-span-2">
          <span className="text-sm font-semibold text-slate-700 dark:text-slate-200">Подпроект</span>
          <select value={value.subprojectId} onChange={(event) => updateField('subprojectId', event.target.value)} className={FIELD_CLASS_NAME} disabled={submitting || !value.projectId || availableSubprojects.length === 0}>
            <option value="">{!value.projectId ? 'Сначала выберите проект' : availableSubprojects.length === 0 ? 'У проекта нет подпроектов' : 'Без подпроекта'}</option>
            {availableSubprojects.map((subproject) => <option key={subproject.id} value={String(subproject.id)}>{subproject.name}</option>)}
          </select>
        </label>

        <label>
          <span className="text-sm font-semibold text-slate-700 dark:text-slate-200">
            Дата
          </span>
          <input
            type="date"
            value={value.date}
            onChange={(event) => updateField('date', event.target.value)}
            className={FIELD_CLASS_NAME}
            disabled={submitting}
          />
        </label>

        <label>
          <span className="text-sm font-semibold text-slate-700 dark:text-slate-200">
            Часы
          </span>
          <input
            type="number"
            min="0.1"
            max="24"
            step="0.1"
            inputMode="decimal"
            value={value.hours}
            onChange={(event) => updateField('hours', event.target.value)}
            placeholder="8"
            className={FIELD_CLASS_NAME}
            disabled={submitting}
          />
        </label>

        <fieldset className="sm:col-span-2 min-w-0">
          <legend className="text-sm font-semibold text-slate-700 dark:text-slate-200">Вид работы</legend>
          <div role="group" aria-label="Вид работы" className="mt-1.5 grid grid-cols-3 gap-2">
            <button
              type="button"
              aria-pressed={!value.isRoad && value.workType === 'SHOREMONTAGE'}
              onClick={() => setValue((current) => ({ ...current, workType: 'SHOREMONTAGE', isRoad: false }))}
              className={WORK_TYPE_OPTION_CLASS(!value.isRoad && value.workType === 'SHOREMONTAGE')}
              disabled={submitting}
            >
              Шефмонтаж
            </button>
            <button
              type="button"
              aria-pressed={!value.isRoad && value.workType === 'PRODUCTION'}
              onClick={() => setValue((current) => ({ ...current, workType: 'PRODUCTION', isRoad: false }))}
              className={WORK_TYPE_OPTION_CLASS(!value.isRoad && value.workType === 'PRODUCTION')}
              disabled={submitting}
            >
              Производство
            </button>
            <button
              type="button"
              aria-pressed={value.isRoad}
              onClick={() => setValue((current) => ({ ...current, isRoad: true }))}
              className={WORK_TYPE_OPTION_CLASS(value.isRoad)}
              disabled={submitting}
            >
              Дорога
            </button>
          </div>
          {value.isRoad && (
            <p className="mt-2 text-xs text-slate-500 dark:text-slate-400">
              За эту дату будет начислена дневная ставка дороги.
            </p>
          )}
        </fieldset>

        <label className="sm:col-span-2">
          <span className="text-sm font-semibold text-slate-700 dark:text-slate-200">
            Описание работы
          </span>
          <textarea
            rows={4}
            maxLength={1000}
            value={value.description}
            onChange={(event) =>
              updateField('description', event.target.value)
            }
            placeholder="Кратко опишите выполненную работу"
            className={`${FIELD_CLASS_NAME} resize-y`}
            disabled={submitting}
          />

          <span className="mt-1 block text-right text-[11px] text-slate-400">
            {value.description.length} / 1000
          </span>
        </label>
      </div>

      {error && (
        <div
          role="alert"
          className="mt-5 rounded-xl border border-rose-200 bg-rose-50 px-4 py-3 text-sm font-medium text-rose-700 dark:border-rose-900 dark:bg-rose-950/30 dark:text-rose-300"
        >
          {error}
        </div>
      )}

      <div className="mt-6 flex flex-col-reverse gap-3 sm:flex-row sm:justify-end">
        <button
          type="button"
          onClick={onCancel}
          disabled={submitting}
          className="rounded-xl border border-slate-200 px-4 py-2.5 text-sm font-semibold text-slate-700 transition-colors hover:bg-slate-50 disabled:cursor-not-allowed disabled:opacity-50 dark:border-slate-700 dark:text-slate-200 dark:hover:bg-slate-800"
        >
          Отмена
        </button>

        <button
          type="submit"
          disabled={submitting}
          className="rounded-xl bg-indigo-600 px-5 py-2.5 text-sm font-semibold text-white shadow-lg shadow-indigo-500/20 transition-colors hover:bg-indigo-700 disabled:cursor-not-allowed disabled:opacity-50"
        >
          {submitting ? 'Сохранение…' : submitLabel}
        </button>
      </div>
    </form>
  );
}