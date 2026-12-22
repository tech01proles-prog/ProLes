import { useState, useEffect, useCallback, useMemo } from 'react';
import { createPortal } from 'react-dom';
import api from '../api/client';
import type {
  SalaryComponentDto, SalaryBreakdownResponse, SalaryRecordDto,
  PayrollCalculationHistoryDto, PayrollExportResponse, UserDto, ProjectDto, SubprojectDto
} from '../types';
import { generateUUID, formatDate, formatDateTimeExact, formatMoney, monthName } from '../lib/utils';
import { exportPayrollToExcel, exportPayrollToPdf, exportMySalaryToExcel, exportMySalaryToPdf } from '../lib/export';
import { usePermissions } from '../hooks/usePermissions';
import { useToast } from '../components/Toast/ToastContext';

const COMPONENT_TYPES = {
  FIXED: { label: 'Фиксированная', description: 'Базовая сумма', color: 'bg-blue-100 text-blue-700 border-blue-200', accent: '#2563eb', soft: '#eff6ff' },
  HOURLY: { label: 'Почасовая', description: 'За каждый отработанный час', color: 'bg-indigo-100 text-indigo-700 border-indigo-200', accent: '#4f46e5', soft: '#eef2ff' },
  PIECE: { label: 'Сдельная', description: 'Фиксированная сумма за проект/подпроект', color: 'bg-orange-100 text-orange-700 border-orange-200', accent: '#ea580c', soft: '#fff7ed' },
  ROAD: { label: 'Дорога', description: 'Оплата за каждый день с отметкой «Дорога» в табеле', color: 'bg-amber-100 text-amber-800 border-amber-200', accent: '#d97706', soft: '#fffbeb' },
  BONUS: { label: 'Бонус', description: 'Дополнительное начисление', color: 'bg-emerald-100 text-emerald-700 border-emerald-200', accent: '#059669', soft: '#ecfdf5' },
  PENALTY: { label: 'Штраф', description: 'Удержание из начислений', color: 'bg-red-100 text-red-700 border-red-200', accent: '#dc2626', soft: '#fef2f2' },
  MARGIN_PERCENT: { label: 'Процент от маржи', description: 'Доля маржи проекта', color: 'bg-purple-100 text-purple-700 border-purple-200', accent: '#9333ea', soft: '#faf5ff' },
} as const;

type SalaryComponentType = keyof typeof COMPONENT_TYPES;

function SalaryTypeIcon({ type, className = 'h-6 w-6' }: { type: SalaryComponentType; className?: string }) {
  const common = { fill: 'none', stroke: 'currentColor', strokeWidth: 1.8, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const };
  return (
    <svg viewBox="0 0 24 24" className={className} aria-hidden="true" {...common}>
      {type === 'FIXED' && <><rect x="3" y="6" width="18" height="14" rx="2" /><path d="M3 10h18M16 14h2" /><path d="M7 4h10" /></>}
      {type === 'HOURLY' && <><circle cx="12" cy="12" r="9" /><path d="M12 7v5l3.5 2" /></>}
      {type === 'PIECE' && <><path d="M3 9.5 12 5l9 4.5-9 4.5-9-4.5Z" /><path d="M3 9.5V18l9 4 9-4V9.5M12 14v8" /><path d="m7.5 7.2 9 4.6" /></>}
      {type === 'ROAD' && <><path d="M4 19 8 5h8l4 14" /><path d="M12 7v3m0 4v3" /><path d="M5 16h14" /></>}
      {type === 'BONUS' && <><path d="m12 3 1.9 5.8L20 11l-6.1 2.2L12 19l-2-5.8L4 11l6-2.2L12 3Z" /><path d="m19 15 .9 2.1L22 18l-2.1.9L19 21l-.9-2.1L16 18l2.1-.9L19 15Z" /></>}
      {type === 'PENALTY' && <><path d="M12 3 20 6v5c0 5-3.3 8.1-8 10-4.7-1.9-8-5-8-10V6l8-3Z" /><path d="M12 7v6M12 16.5h.01" /></>}
      {type === 'MARGIN_PERCENT' && <><path d="M4 19V5M4 19h17" /><path d="m7 15 4-4 3 2 5-6" /><circle cx="7" cy="7" r="1.5" /><circle cx="18" cy="7" r="1.5" /></>}
    </svg>
  );
}

type EmployeeBalanceTransaction = { id: string; transactionType: string; amount: number; comment: string; createdByName: string; createdAt: number };
type EmployeeBalance = { userId: string; balance: number; transactions: EmployeeBalanceTransaction[] };

type ApplyEmployeeSettings = {
  selected: boolean;
  amount: string;
  ratePerHour: string;
  ratePerUnit: string;
  commentFilter: string;
  workType: 'SHOREMONTAGE_RF' | 'SHOREMONTAGE_RB' | 'PRODUCTION';
};

function getHourlyWorkTypeLabel(workType?: string | null): string {
  switch (workType) {
    case 'SHOREMONTAGE_RF': return 'Шефмонтаж РФ';
    case 'SHOREMONTAGE_RB': return 'Шефмонтаж РБ';
    case 'SHOREMONTAGE': return 'Шефмонтаж';
    case 'PRODUCTION': return 'Производство';
    default: return '';
  }
}

export function PayrollPage() {
  const [user, setUser] = useState<UserDto | null>(null);
  const [tab, setTab] = useState<'my' | 'all'>('my');

  // Личные данные
  const [myComponents, setMyComponents] = useState<SalaryComponentDto[]>([]);
  const [myRecords, setMyRecords] = useState<SalaryRecordDto[]>([]);
  const [breakdown, setBreakdown] = useState<SalaryBreakdownResponse | null>(null);
  const [calcPeriod, setCalcPeriod] = useState(() => {
    const d = new Date();
    return { year: d.getFullYear(), month: d.getMonth() + 1 };
  });

  // Админ данные
  const [allRecords, setAllRecords] = useState<SalaryRecordDto[]>([]);
  const [calculationHistory, setCalculationHistory] = useState<PayrollCalculationHistoryDto[]>([]);
  const [exportData, setExportData] = useState<PayrollExportResponse | null>(null);
  const [allUsers, setAllUsers] = useState<UserDto[]>([]);
  const [allProjects, setAllProjects] = useState<ProjectDto[]>([]);
  const [selectedEmployeeId, setSelectedEmployeeId] = useState('');
  const [employeeComponents, setEmployeeComponents] = useState<SalaryComponentDto[]>([]);
  const [expandedHistoryId, setExpandedHistoryId] = useState<string | null>(null);
  const [employeeBalance, setEmployeeBalance] = useState<EmployeeBalance | null>(null);
  const [resettingBalance, setResettingBalance] = useState(false);
  const [withholdingAmount, setWithholdingAmount] = useState('');
  const [repaymentAmount, setRepaymentAmount] = useState('');
  const [adjustmentComment, setAdjustmentComment] = useState('');
  const [employeeLoading, setEmployeeLoading] = useState(false);
  const [exportPeriod, setExportPeriod] = useState(() => {
    const d = new Date();
    return { year: d.getFullYear(), month: d.getMonth() + 1 };
  });

  // Форма добавления компонента
  const [showForm, setShowForm] = useState(false);
  const [editingComponentId, setEditingComponentId] = useState<string | null>(null);
  const [editingForUserId, setEditingForUserId] = useState<string | null>(null);
  const [applyingComponent, setApplyingComponent] = useState<SalaryComponentDto | null>(null);
  const [applyEmployeeSettings, setApplyEmployeeSettings] = useState<Record<string, ApplyEmployeeSettings>>({});
  const [applying, setApplying] = useState(false);
  const [form, setForm] = useState({
    type: 'HOURLY' as keyof typeof COMPONENT_TYPES,
    amount: '',
    projectId: '',
    subprojectId: '',
    ratePerHour: '',
    ratePerUnit: '',
    commentFilter: '',
    workType: 'PRODUCTION' as 'SHOREMONTAGE_RF' | 'SHOREMONTAGE_RB' | 'PRODUCTION',
    pieceUnit: 'FIXED' as 'ENTRY' | 'DAY' | 'FIXED',
    description: '',
    effectiveFrom: new Date().toISOString().slice(0, 10),
    effectiveTo: '',
    periodYear: new Date().getFullYear(),
    periodMonth: new Date().getMonth() + 1,
    renew: false,
  });
  const formSubprojects = useMemo<SubprojectDto[]>(() => allProjects.find((project) => project.id === form.projectId)?.subprojects?.filter((subproject) => subproject.isActive) || [], [allProjects, form.projectId]);
  const [loading, setLoading] = useState(true);
  const [calculating, setCalculating] = useState(false);
  const [saving, setSaving] = useState(false);

  const { can } = usePermissions();
  const { addToast } = useToast();
  const canViewEmployees = can('employees', 'view');
  const canManageEmployeePayroll = can('payroll', 'view') && (can('payroll', 'create') || can('payroll', 'edit') || can('payroll', 'delete'));
  const isSuperAdmin = user?.role?.trim().toLowerCase() === 'superadmin';

  const loadEmployeeComponents = useCallback(async (employeeId: string, year: number, month: number) => {
    if (!employeeId) {
      setEmployeeComponents([]);
      return;
    }
    setEmployeeLoading(true);
    try {
      const { data } = await api.get<SalaryComponentDto[]>(`/payroll/components/${employeeId}`, {
        params: { year, month },
      });
      setEmployeeComponents(data || []);
    } catch (err) {
      console.error(err);
      addToast('Не удалось загрузить компоненты сотрудника', 'error');
    } finally {
      setEmployeeLoading(false);
    }
  }, [addToast]);

  const loadEmployeeBalance = useCallback(async (employeeId: string) => {
    if (!employeeId) { setEmployeeBalance(null); return; }
    try {
      const { data } = await api.get<EmployeeBalance>(`/payroll/balance/${employeeId}`);
      setEmployeeBalance(data);
    } catch (err) {
      console.error(err);
      setEmployeeBalance(null);
    }
  }, []);

  const handleResetEmployeeBalance = async () => {
    if (!selectedEmployeeId || !employeeBalance || Math.abs(employeeBalance.balance) < 0.005) return;
    if (!window.confirm(`Обнулить баланс удержаний сотрудника на сумму ${formatMoney(employeeBalance.balance)}? История операций сохранится.`)) return;

    setResettingBalance(true);
    try {
      await api.post(`/payroll/balance/${selectedEmployeeId}/reset`);
      await loadEmployeeBalance(selectedEmployeeId);
      addToast('Баланс удержаний обнулён', 'success');
    } catch (error) {
      console.error('Failed to reset employee balance:', error);
      addToast('Не удалось обнулить баланс удержаний', 'error');
    } finally {
      setResettingBalance(false);
    }
  };

  const handleCalculateEmployee = async () => {
    if (!selectedEmployeeId) return;
    setCalculating(true);
    try {
      const { data } = await api.post<SalaryBreakdownResponse>('/payroll/calculate', {
        userId: selectedEmployeeId,
        year: exportPeriod.year,
        month: exportPeriod.month,
        withholdingAmount: Number(withholdingAmount) || 0,
        withholdingRepaymentAmount: Number(repaymentAmount) || 0,
        comment: adjustmentComment.trim(),
      });
      const [historyRows] = await Promise.all([loadAdminData(), loadMyData(), loadEmployeeBalance(selectedEmployeeId)]);
      const latestHistoryEntry = historyRows
        .filter((entry) => entry.salaryRecordId === data.id)
        .sort((a, b) => b.createdAt - a.createdAt)[0];
      if (latestHistoryEntry) setExpandedHistoryId(latestHistoryEntry.id);
      setWithholdingAmount('');
      setRepaymentAmount('');
      setAdjustmentComment('');
      addToast(`Зарплата сотрудника рассчитана за ${monthName(exportPeriod.month)} ${exportPeriod.year}`, 'success');
    } catch (err) {
      console.error(err);
      addToast('Ошибка расчёта зарплаты сотрудника', 'error');
    } finally {
      setCalculating(false);
    }
  };

  useEffect(() => {
    const stored = localStorage.getItem('proles_user');
    if (stored) {
      try {
        setUser(JSON.parse(stored));
      } catch {}
    }
  }, []);

  const loadMyData = useCallback(async () => {
    if (!user) return;
    setLoading(true);

    const [projRes, usersRes] = await Promise.allSettled([
      api.get<ProjectDto[]>('/projects'),
      canViewEmployees ? api.get<UserDto[]>('/users') : Promise.resolve({ data: [] }),
    ]);
    setAllProjects(projRes.status === 'fulfilled' ? projRes.value.data : []);
    setAllUsers(usersRes.status === 'fulfilled' ? usersRes.value.data : []);

    try {
      const [compRes, recRes] = await Promise.allSettled([
        api.get<SalaryComponentDto[]>(`/payroll/components/${user.id}`, { params: { year: calcPeriod.year, month: calcPeriod.month } }),
        api.get<SalaryRecordDto[]>('/payroll/records'),
      ]);
      setMyComponents(compRes.status === 'fulfilled' ? compRes.value.data : []);
      if (recRes.status === 'fulfilled') {
        setMyRecords(recRes.value.data.filter(r => r.userId === user.id));
        setAllRecords(recRes.value.data);
      }
    } catch (err) {
      console.error(err);
    } finally {
      setLoading(false);
    }
  }, [user, canViewEmployees, canManageEmployeePayroll, calcPeriod.year, calcPeriod.month]);

  const loadAdminData = useCallback(async (): Promise<PayrollCalculationHistoryDto[]> => {
    if (!canManageEmployeePayroll) return [];
    setLoading(true);
    try {
      const [usersRes, projRes, recRes, payrollUsersRes, historyRes] = await Promise.allSettled([
        canViewEmployees ? api.get<UserDto[]>('/users') : Promise.resolve({ data: [] }),
        api.get<ProjectDto[]>('/projects'),
        api.get<SalaryRecordDto[]>('/payroll/records'),
        canManageEmployeePayroll ? api.get<UserDto[]>('/payroll/users') : Promise.resolve({ data: [] }),
        api.get<PayrollCalculationHistoryDto[]>('/payroll/calculation-history'),
      ]);
      setAllUsers(
        usersRes.status === 'fulfilled' && usersRes.value.data.length > 0
          ? usersRes.value.data
          : payrollUsersRes.status === 'fulfilled' ? payrollUsersRes.value.data : []
      );
      setAllProjects(projRes.status === 'fulfilled' ? projRes.value.data : []);
      setAllRecords(recRes.status === 'fulfilled' ? recRes.value.data : []);
      const history = historyRes.status === 'fulfilled' ? historyRes.value.data : [];
      setCalculationHistory(history);
      return history;
    } catch (err) {
      console.error(err);
      return [];
    } finally {
      setLoading(false);
    }
  }, [canViewEmployees, canManageEmployeePayroll]);

  useEffect(() => {
    if (tab === 'my') loadMyData();
    else loadAdminData();
  }, [tab, loadMyData, loadAdminData]);

  useEffect(() => {
    if (selectedEmployeeId) {
      void loadEmployeeComponents(selectedEmployeeId, exportPeriod.year, exportPeriod.month);
    }
  }, [selectedEmployeeId, exportPeriod.year, exportPeriod.month, loadEmployeeComponents]);

  const handleCalculate = async () => {
    if (!user) return;
    setCalculating(true);
    try {
      const { data } = await api.post<SalaryBreakdownResponse>('/payroll/calculate', {
        userId: user.id,
        year: calcPeriod.year,
        month: calcPeriod.month,
      });
      setBreakdown(data);
      await loadMyData();
    } catch (err) {
      alert('Ошибка расчёта зарплаты');
    } finally {
      setCalculating(false);
    }
  };

  const handleLoadExport = async () => {
    setLoading(true);
    try {
      const { data } = await api.get<PayrollExportResponse>('/payroll/export', {
        params: { year: exportPeriod.year, month: exportPeriod.month },
      });
      setExportData(data);
    } catch (err) {
      alert('Ошибка загрузки экспорта');
    } finally {
      setLoading(false);
    }
  };

  const openNewComponent = (targetUserId: string, year: number, month: number) => {
    const effectiveFrom = `${year}-${String(month).padStart(2, '0')}-01`;
    setEditingComponentId(null);
    setEditingForUserId(targetUserId);
    setForm({
      type: 'HOURLY', amount: '', projectId: '', subprojectId: '',
      ratePerHour: '', ratePerUnit: '', commentFilter: '', workType: 'PRODUCTION', pieceUnit: 'FIXED', description: '',
      effectiveFrom, effectiveTo: '', periodYear: year, periodMonth: month, renew: false,
    });
    setShowForm(true);
  };

  const handleAddComponent = async () => {
    const targetUserId = editingForUserId || user?.id;
    if (!targetUserId) return;

    const isEditing = Boolean(editingComponentId);
    if (isEditing && !can('payroll', 'edit')) {
      addToast('Нет права на редактирование компонентов зарплаты', 'error');
      return;
    }
    if (!isEditing && !can('payroll', 'create')) {
      addToast('Нет права на добавление компонентов зарплаты', 'error');
      return;
    }

    if (form.type === 'ROAD' && (!Number.isFinite(Number(form.amount)) || Number(form.amount) <= 0)) {
      addToast('Укажи положительную сумму за день дороги', 'error');
      return;
    }
    if (form.type === 'HOURLY' && (!Number.isFinite(Number(form.ratePerHour)) || Number(form.ratePerHour) <= 0)) {
      addToast('Укажи положительную почасовую ставку', 'error');
      return;
    }
    if (form.type === 'PIECE' && form.pieceUnit === 'DAY' &&
        (!Number.isInteger(Number(form.amount)) || Number(form.amount) < 1)
    ) {
      addToast('Для сдельной оплаты за дни укажи минимальное целое количество рабочих дней', 'error');
      return;
    }
    if (form.type === 'PIECE' && form.pieceUnit === 'FIXED' &&
        (!Number.isFinite(Number(form.amount)) || Number(form.amount) <= 0)
    ) {
      addToast('Укажи положительную сумму сделки', 'error');
      return;
    }

    setSaving(true);
    try {
      const payload = {
        id: editingComponentId || generateUUID(),
        userId: targetUserId,
        type: form.type,
        amount: parseFloat(form.amount) || 0,
        projectId: form.projectId || null,
        subprojectId: form.subprojectId || null,
        ratePerHour: form.ratePerHour ? parseFloat(form.ratePerHour) : null,
        ratePerUnit: form.type === 'PIECE' && form.pieceUnit !== 'FIXED' && form.ratePerUnit ? parseFloat(form.ratePerUnit) : null,
        commentFilter: form.type === 'HOURLY' || (form.type === 'PIECE' && form.pieceUnit !== 'FIXED') ? form.commentFilter.trim() : '',
        workType: form.type === 'HOURLY' ? form.workType : null,
        pieceUnit: form.type === 'PIECE' ? form.pieceUnit : 'ENTRY',
        allowDuplicate: false,
        description: form.description,
        effectiveFrom: form.effectiveFrom,
        effectiveTo: form.effectiveTo || null,
        periodYear: form.periodYear,
        periodMonth: form.periodMonth,
        renew: form.type === 'HOURLY' || form.renew,
        isActive: true,
      };
      
      const saveComponent = (allowDuplicate: boolean) => {
        const confirmedPayload = { ...payload, allowDuplicate };
        return editingComponentId
          ? api.put(`/payroll/components/${editingComponentId}`, confirmedPayload)
          : api.post('/payroll/components', confirmedPayload);
      };

      try {
        await saveComponent(false);
      } catch (requestError) {
        const response = (requestError as {
          response?: { status?: number; data?: { code?: string; message?: string } };
        }).response;
        if (response?.status !== 409 || response.data?.code !== 'duplicate_component') {
          throw requestError;
        }
        const confirmed = window.confirm(
          response.data.message || 'Такой компонент уже есть. Всё равно добавить новый компонент?'
        );
        if (!confirmed) return;
        await saveComponent(true);
      }
      
      setShowForm(false);
      setEditingComponentId(null);
      setEditingForUserId(null);
      const resetDate = `${form.periodYear}-${String(form.periodMonth).padStart(2, '0')}-01`;
      setForm({
        type: 'HOURLY', amount: '', projectId: '', subprojectId: '',
        ratePerHour: '', ratePerUnit: '', commentFilter: '', workType: 'PRODUCTION', pieceUnit: 'FIXED', description: '',
        effectiveFrom: resetDate, effectiveTo: '', periodYear: form.periodYear,
        periodMonth: form.periodMonth, renew: false,
      });
      if (tab === 'my') await loadMyData();
      else await loadAdminData();
      if (selectedEmployeeId) await loadEmployeeComponents(selectedEmployeeId, exportPeriod.year, exportPeriod.month);
      addToast(`Компонент зарплаты "${COMPONENT_TYPES[payload.type].label}" успешно ${editingComponentId ? 'обновлен' : 'добавлен'}`, 'success');
    } catch (err) {
      addToast('Ошибка сохранения компонента зарплаты', 'error');
    } finally {
      setSaving(false);
    }
  };

  const handleEditComponent = (component: SalaryComponentDto) => {
    const selected = tab === 'all' ? exportPeriod : calcPeriod;
    const periodYear = component.periodYear ?? selected.year;
    const periodMonth = component.periodMonth ?? selected.month;
    const monthStart = `${periodYear}-${String(periodMonth).padStart(2, '0')}-01`;
    const componentIsLegacy = component.periodYear == null;
    const effectiveFrom = componentIsLegacy && component.effectiveFrom < monthStart
      ? monthStart
      : component.effectiveFrom;
    const effectiveTo = component.effectiveTo || '';

    setEditingComponentId(component.id);
    setEditingForUserId(component.userId);
    setForm({
      type: component.type,
      amount: component.amount.toString(),
      projectId: component.projectId || '',
      subprojectId: component.subprojectId || '',
      ratePerHour: component.ratePerHour?.toString() || '',
      ratePerUnit: component.ratePerUnit?.toString() || '',
      commentFilter: component.commentFilter || '',
      workType: component.workType || 'PRODUCTION',
      pieceUnit: component.pieceUnit || (component.type === 'PIECE' ? 'ENTRY' : 'FIXED'),
      description: component.description,
      effectiveFrom,
      effectiveTo,
      periodYear,
      periodMonth,
      renew: component.renew,
    });
    setShowForm(true);
  };

  const openApplyTo = (component: SalaryComponentDto) => {
    const targets = allUsers.filter((employee) => employee.id !== component.userId);
    const initial: Record<string, ApplyEmployeeSettings> = {};
    targets.forEach((employee) => {
      initial[employee.id] = {
        selected: false,
        amount: component.amount.toString(),
        ratePerHour: component.ratePerHour?.toString() || '',
        ratePerUnit: component.ratePerUnit?.toString() || '',
        commentFilter: component.commentFilter || '',
        workType: component.workType || 'PRODUCTION',
      };
    });
    setApplyEmployeeSettings(initial);
    setApplyingComponent(component);
  };

  const updateApplyEmployee = (employeeId: string, patch: Partial<ApplyEmployeeSettings>) => {
    setApplyEmployeeSettings((current) => ({
      ...current,
      [employeeId]: { ...current[employeeId], ...patch },
    }));
  };

  const handleApplyComponent = async () => {
    if (!applyingComponent || !can('payroll', 'create')) return;
    const selected = Object.entries(applyEmployeeSettings).filter(([, settings]) => settings.selected);
    if (selected.length === 0) {
      addToast('Выберите сотрудников для применения компонента', 'error');
      return;
    }

    const toNumberOrNull = (value: string) => value.trim() === '' ? null : Number(value);
    const employees = selected.map(([userId, settings]) => ({
      userId,
      amount: toNumberOrNull(settings.amount),
      ratePerHour: toNumberOrNull(settings.ratePerHour),
      ratePerUnit: toNumberOrNull(settings.ratePerUnit),
      commentFilter: settings.commentFilter,
      workType: applyingComponent.type === 'HOURLY' ? settings.workType : null,
    }));

    const invalidNumber = employees.some((employee) =>
      [employee.amount, employee.ratePerHour, employee.ratePerUnit]
        .some((value) => value !== null && (!Number.isFinite(value) || value < 0))
    );
    if (invalidNumber) {
      addToast('Проверьте ставки: они должны быть неотрицательными числами', 'error');
      return;
    }
    if (applyingComponent.type === 'ROAD' && employees.some((employee) => employee.amount === null || employee.amount <= 0)) {
      addToast('Для компонента «Дорога» у каждого сотрудника должна быть указана положительная сумма за день', 'error');
      return;
    }
    if (applyingComponent.type === 'HOURLY' && employees.some((employee) => employee.ratePerHour === null || employee.ratePerHour <= 0)) {
      addToast('Для почасового компонента у каждого сотрудника должна быть указана положительная ставка', 'error');
      return;
    }

    setApplying(true);
    const payload = {
      sourceComponentId: applyingComponent.id,
      employees,
      allowDuplicates: false,
    };
    try {
      let response;
      try {
        response = await api.post<{ createdIds: string[] }>('/payroll/components/apply-to', payload);
      } catch (requestError) {
        const errorResponse = (requestError as {
          response?: { status?: number; data?: { code?: string; message?: string; employeeIds?: string[] } };
        }).response;
        if (errorResponse?.status !== 409 || errorResponse.data?.code !== 'duplicate_component') {
          throw requestError;
        }
        const duplicateNames = (errorResponse.data.employeeIds || [])
          .map((id) => allUsers.find((employee) => employee.id === id)?.name)
          .filter(Boolean);
        const prompt = [
          errorResponse.data.message || 'У некоторых сотрудников такой компонент уже есть.',
          duplicateNames.length ? `\n\nДубликаты: ${duplicateNames.join(', ')}` : '',
          '\n\nВсё равно добавить новый компонент?',
        ].join('');
        if (!window.confirm(prompt)) return;
        response = await api.post<{ createdIds: string[] }>('/payroll/components/apply-to', {
          ...payload,
          allowDuplicates: true,
        });
      }

      setApplyingComponent(null);
      setApplyEmployeeSettings({});
      await loadAdminData();
      if (selectedEmployeeId) await loadEmployeeComponents(selectedEmployeeId, exportPeriod.year, exportPeriod.month);
      addToast(`Компонент применён к сотрудникам: ${response.data.createdIds.length}`, 'success');
    } catch (error) {
      console.error('Failed to apply salary component:', error);
      addToast('Не удалось применить компонент к сотрудникам', 'error');
    } finally {
      setApplying(false);
    }
  };

  const handleDeleteComponent = async (component: SalaryComponentDto) => {
    if (!confirm('Удалить компонент только в выбранном месяце? Прошлые месяцы останутся без изменений.')) return;
    const selected = tab === 'all' ? exportPeriod : calcPeriod;
    const year = component.periodYear ?? selected.year;
    const month = component.periodMonth ?? selected.month;
    try {
      await api.delete(`/payroll/components/${component.id}`, { params: { year, month } });
      if (tab === 'my') await loadMyData();
      else await loadAdminData();
      if (selectedEmployeeId) await loadEmployeeComponents(selectedEmployeeId, exportPeriod.year, exportPeriod.month);
      addToast('Компонент отключён в выбранном месяце; предыдущая история сохранена', 'success');
    } catch (err) {
      addToast('Не удалось удалить компонент зарплаты', 'error');
    }
  };

  const handleCopyPreviousMonth = async (targetUserId: string, year: number, month: number) => {
    if (!targetUserId) return;
    try {
      const { data } = await api.post<{ copied: number }>('/payroll/components/copy-previous', {
        userId: targetUserId,
        year,
        month,
      });
      if (targetUserId === selectedEmployeeId) {
        await loadEmployeeComponents(targetUserId, year, month);
      }
      if (targetUserId === user?.id) {
        await loadMyData();
      }
      addToast(data.copied
        ? `Добавлено компонентов из прошлого месяца: ${data.copied}`
        : 'Все компоненты прошлого месяца уже перенесены или продлеваются автоматически', 'success');
    } catch (err) {
      addToast('Не удалось дополнить компоненты прошлого месяца', 'error');
    }
  };

  const handleDeleteCalculationHistory = async (historyId: string) => {
    if (!window.confirm('Удалить только запись из истории расчётов? Сама зарплата и статус выплаты не изменятся.')) return;
    try {
      await api.delete(`/payroll/calculation-history/${historyId}`);
      setCalculationHistory((current) => current.filter((entry) => entry.id !== historyId));
      addToast('Запись удалена из истории расчётов', 'success');
    } catch (error) {
      console.error('Failed to delete payroll calculation history:', error);
      addToast('Не удалось удалить запись из истории расчётов', 'error');
    }
  };

  const handleUpdateStatus = async (recordId: string, status: 'approved' | 'paid') => {
    if (
      status === 'paid' &&
      !window.confirm('Подтвердить выплату этой зарплаты? После выплаты перерасчёт будет заблокирован.')
    ) {
      return;
    }

    try {
      await api.put(`/payroll/records/${recordId}/status`, { status });
      await Promise.all([loadAdminData(), loadMyData()]);
      addToast(
        status === 'paid'
          ? 'Зарплата отмечена как выплаченная. Уведомление сотруднику отправлено системой.'
          : 'Расчёт зарплаты утверждён',
        'success',
      );
    } catch (error) {
      console.error('Failed to update payroll status:', error);
      addToast(
        status === 'paid'
          ? 'Не удалось отметить выплату. Возможно, статус уже изменился.'
          : 'Не удалось утвердить расчёт зарплаты',
        'error',
      );
    }
  };

  const sortedCalculationHistory = useMemo(
    () => [...calculationHistory].sort((a, b) => b.createdAt - a.createdAt),
    [calculationHistory],
  );
  const latestCalculationByRecordId = useMemo(() => {
    const latest = new Map<string, string>();
    sortedCalculationHistory.forEach((entry) => {
      if (!latest.has(entry.salaryRecordId)) latest.set(entry.salaryRecordId, entry.id);
    });
    return latest;
  }, [sortedCalculationHistory]);

  return (
    <div className="space-y-6 max-w-6xl mx-auto">
      <div>
        <h1 className="text-2xl font-bold text-slate-900">💰 Зарплата</h1>
        <p className="text-sm text-slate-500 mt-1">Расчёт, компоненты и история выплат</p>
      </div>

      {applyingComponent && createPortal(
        <div className="proles-modal-backdrop" onClick={() => !applying && setApplyingComponent(null)}>
          <div className="proles-modal" onClick={(event) => event.stopPropagation()} style={{ maxWidth: '64rem' }}>
            <div className="proles-modal-header">
              <div className="proles-modal-title">
                <div className="proles-modal-icon">👥</div>
                <div>
                  <div>Применить компонент к сотрудникам</div>
                  <div style={{ fontSize: '0.75rem', fontWeight: 500, opacity: 0.85, marginTop: 2 }}>
                    {COMPONENT_TYPES[applyingComponent.type].label} · настройки можно изменить для каждого сотрудника
                  </div>
                </div>
              </div>
              <button onClick={() => setApplyingComponent(null)} className="proles-modal-close" disabled={applying}>✕</button>
            </div>
            <div className="proles-modal-body space-y-3">
              <div className="rounded-xl border border-indigo-200 bg-indigo-50/70 p-3 text-sm text-indigo-900">
                <div className="font-semibold">
                  Проект: {applyingComponent.projectId ? allProjects.find((project) => project.id === applyingComponent.projectId)?.name || 'Проект' : 'Без проекта'}
                  {applyingComponent.subprojectName ? ` · Подпроект: ${applyingComponent.subprojectName}` : ' · Без подпроекта'}
                </div>
                <div className="mt-1 text-xs text-indigo-700">
                  Проект и подпроект копируются без изменений. Для каждого сотрудника можно настроить только ставку, фильтры и вид работы.
                </div>
              </div>

              <div className="flex items-center justify-between gap-3">
                <div className="text-sm font-semibold text-slate-800 dark:text-slate-100">
                  Сотрудники ({Object.values(applyEmployeeSettings).filter((settings) => settings.selected).length} выбрано)
                </div>
                <button
                  type="button"
                  onClick={() => {
                    const allSelected = Object.values(applyEmployeeSettings).every((settings) => settings.selected);
                    setApplyEmployeeSettings((current) => Object.fromEntries(
                      Object.entries(current).map(([employeeId, settings]) => [employeeId, { ...settings, selected: !allSelected }])
                    ));
                  }}
                  className="text-xs font-semibold text-indigo-700 hover:text-indigo-900"
                  disabled={applying || Object.keys(applyEmployeeSettings).length === 0}
                >
                  {Object.values(applyEmployeeSettings).every((settings) => settings.selected) ? 'Снять выбор' : 'Выбрать всех'}
                </button>
              </div>

              <div className="max-h-[55vh] space-y-2 overflow-y-auto pr-1">
                {allUsers.filter((employee) => employee.id !== applyingComponent.userId).map((employee) => {
                  const settings = applyEmployeeSettings[employee.id];
                  if (!settings) return null;
                  const needsFilter = applyingComponent.type === 'HOURLY' ||
                    (applyingComponent.type === 'PIECE' && applyingComponent.pieceUnit !== 'FIXED');
                  return (
                    <div key={employee.id} className={`rounded-xl border p-3 ${settings.selected ? 'border-indigo-300 bg-indigo-50/40 dark:border-indigo-700 dark:bg-indigo-950/20' : 'border-slate-200 bg-white dark:border-slate-700 dark:bg-slate-900'}`}>
                      <label className="flex cursor-pointer items-center gap-2">
                        <input
                          type="checkbox"
                          checked={settings.selected}
                          disabled={applying}
                          onChange={(event) => updateApplyEmployee(employee.id, { selected: event.target.checked })}
                          className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
                        />
                        <span className="font-semibold text-sm text-slate-900 dark:text-slate-100">
                          {employee.name || `${employee.lastName} ${employee.firstName}`}
                        </span>
                        {employee.position && <span className="text-xs text-slate-500">{employee.position}</span>}
                      </label>

                      {settings.selected && (
                        <div className="mt-3 grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-3">
                          {applyingComponent.type !== 'HOURLY' && (
                            <label className="text-xs font-medium text-slate-600 dark:text-slate-300">
                              {applyingComponent.type === 'ROAD' ? 'Сумма за день' : applyingComponent.type === 'PIECE' && applyingComponent.pieceUnit === 'DAY' ? 'Количество дней' : applyingComponent.type === 'PIECE' && applyingComponent.pieceUnit !== 'FIXED' ? 'Количество единиц' : 'Сумма'}
                              <input
                                type="number"
                                min="0"
                                step="0.01"
                                value={settings.amount}
                                disabled={applying}
                                onChange={(event) => updateApplyEmployee(employee.id, { amount: event.target.value })}
                                className="input mt-1 w-full"
                              />
                            </label>
                          )}
                          {applyingComponent.type === 'HOURLY' && (
                            <>
                              <label className="text-xs font-medium text-slate-600 dark:text-slate-300">
                                Ставка за час
                                <input
                                  type="number"
                                  min="0"
                                  step="0.01"
                                  value={settings.ratePerHour}
                                  disabled={applying}
                                  onChange={(event) => updateApplyEmployee(employee.id, { ratePerHour: event.target.value })}
                                  className="input mt-1 w-full"
                                />
                              </label>
                              <label className="text-xs font-medium text-slate-600 dark:text-slate-300">
                                Вид работы
                                <select
                                  value={settings.workType}
                                  disabled={applying}
                                  onChange={(event) => updateApplyEmployee(employee.id, { workType: event.target.value as ApplyEmployeeSettings['workType'] })}
                                  className="input mt-1 w-full bg-white dark:bg-slate-900"
                                >
                                  <option value="SHOREMONTAGE_RF">Шефмонтаж РФ</option>
                                  <option value="SHOREMONTAGE_RB">Шефмонтаж РБ</option>
                                  <option value="PRODUCTION">Производство</option>
                                </select>
                              </label>
                            </>
                          )}
                          {applyingComponent.type === 'PIECE' && applyingComponent.pieceUnit !== 'FIXED' && (
                            <label className="text-xs font-medium text-slate-600 dark:text-slate-300">
                              Ставка за {applyingComponent.pieceUnit === 'DAY' ? 'день' : 'единицу'}
                              <input
                                type="number"
                                min="0"
                                step="0.01"
                                value={settings.ratePerUnit}
                                disabled={applying}
                                onChange={(event) => updateApplyEmployee(employee.id, { ratePerUnit: event.target.value })}
                                className="input mt-1 w-full"
                              />
                            </label>
                          )}
                          {needsFilter && (
                            <label className="text-xs font-medium text-slate-600 dark:text-slate-300 sm:col-span-2 lg:col-span-3">
                              Фильтр по комментарию
                              <input
                                type="text"
                                value={settings.commentFilter}
                                disabled={applying}
                                onChange={(event) => updateApplyEmployee(employee.id, { commentFilter: event.target.value })}
                                className="input mt-1 w-full"
                                placeholder="Ключевые слова через запятую"
                              />
                            </label>
                          )}
                        </div>
                      )}
                    </div>
                  );
                })}
                {allUsers.filter((employee) => employee.id !== applyingComponent.userId).length === 0 && (
                  <div className="rounded-xl border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
                    Нет других сотрудников для применения компонента.
                  </div>
                )}
              </div>
            </div>
            <div className="proles-modal-footer">
              <button type="button" onClick={() => setApplyingComponent(null)} disabled={applying} className="proles-btn-cancel">Отмена</button>
              <button type="button" onClick={() => void handleApplyComponent()} disabled={applying || !Object.values(applyEmployeeSettings).some((settings) => settings.selected)} className="proles-btn-save">
                {applying ? '⏳ Применение…' : 'Применить выбранным'}
              </button>
            </div>
          </div>
        </div>,
        document.body
      )}

      {/* 🌲 PROLES MODAL: Компонент зарплаты — общий для вкладок */}
            {showForm && (can('payroll', 'create') || can('payroll', 'edit')) && createPortal(
              <div className="proles-modal-backdrop" onClick={() => setShowForm(false)}>
                <div className="proles-modal" onClick={(e) => e.stopPropagation()} style={{ maxWidth: '36rem' }}>
                  <div className="proles-modal-header">
                    <div className="proles-modal-title">
                      <div className="proles-modal-icon">💰</div>
                      <div>
                        <div>{editingComponentId 
                          ? '✏️ Редактирование компонента'
                          : editingForUserId && editingForUserId !== user?.id
                          ? `Компонент для: ${allUsers.find(u => u.id === editingForUserId)?.name || ''}`
                          : 'Новый компонент'}</div>
                        <div style={{ fontSize: '0.75rem', fontWeight: 500, opacity: 0.85, marginTop: 2 }}>
                          Настройка параметров оплаты
                        </div>
                      </div>
                    </div>
                    <button onClick={() => setShowForm(false)} className="proles-modal-close">✕</button>
                  </div>
                  <div className="proles-modal-body">
                    <div className="proles-modal-section">
                      <div className="proles-modal-section-title">Тип компонента</div>
                      <p className="text-xs text-slate-500 dark:text-slate-400 mb-3">
                        Выберите, как будет рассчитываться начисление.
                      </p>
                      <div className="grid grid-cols-2 sm:grid-cols-3 gap-2.5">
                        {Object.entries(COMPONENT_TYPES).map(([key, cfg]) => {
                          const type = key as SalaryComponentType;
                          const isMarginPercent = type === 'MARGIN_PERCENT';
                          const canSelectMargin = can('payroll', 'edit');
                          const selected = form.type === type;

                          if (isMarginPercent && !canSelectMargin) return null;

                          return (
                            <button
                              key={type}
                              type="button"
                              onClick={() => setForm(current => ({ ...current, type }))}
                              className={`group relative flex min-h-[128px] flex-col items-start rounded-2xl border-2 p-3.5 text-left transition-all duration-150 hover:-translate-y-0.5 hover:shadow-md focus:outline-none focus-visible:ring-2 focus-visible:ring-offset-2 ${selected ? 'shadow-sm' : 'border-slate-200 bg-white hover:border-slate-300 dark:border-slate-700 dark:bg-slate-900'}`}
                              style={selected ? { borderColor: cfg.accent, background: cfg.soft, color: cfg.accent } : undefined}
                              title={isMarginPercent && !canSelectMargin ? 'Доступно только менеджерам' : cfg.description}
                              aria-pressed={selected}
                            >
                              <span
                                className="mb-3 flex h-10 w-10 items-center justify-center rounded-xl"
                                style={{ backgroundColor: selected ? '#ffffffcc' : cfg.soft, color: cfg.accent }}
                              >
                                <SalaryTypeIcon type={type} className="h-6 w-6" />
                              </span>
                              <span className={`text-sm font-bold leading-tight ${selected ? '' : 'text-slate-800 dark:text-slate-100'}`}>{cfg.label}</span>
                              <span className={`mt-1 text-[11px] leading-snug ${selected ? 'opacity-80' : 'text-slate-500 dark:text-slate-400'}`}>{cfg.description}</span>
                              {selected && (
                                <span className="absolute right-2.5 top-2.5 flex h-5 w-5 items-center justify-center rounded-full text-white" style={{ backgroundColor: cfg.accent }} aria-label="Выбрано">
                                  <svg viewBox="0 0 20 20" className="h-3.5 w-3.5" fill="none" stroke="currentColor" strokeWidth="2.5"><path d="m4 10 4 4 8-8" /></svg>
                                </span>
                              )}
                            </button>
                          );
                        })}
                      </div>
                    </div>
                    <div className="proles-modal-section">
                      <div className="proles-modal-section-title">Параметры</div>
                      <div className="proles-modal-grid">
                        {(form.type === 'FIXED' || form.type === 'BONUS' || form.type === 'PENALTY') && (
                          <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                            <label>{form.type === 'FIXED' ? 'Фиксированная сумма' : form.type === 'PENALTY' ? 'Сумма штрафа' : 'Сумма бонуса'}</label>
                            <input type="number" step="0.01" placeholder="0.00" value={form.amount} onChange={(e) => setForm({ ...form, amount: e.target.value })} className="input" />
                          </div>
                        )}
                        {form.type === 'MARGIN_PERCENT' && (
                          <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                            <label>% от маржи</label>
                            <input type="number" step="0.01" placeholder="0.00" value={form.amount} onChange={(e) => setForm({ ...form, amount: e.target.value })} className="input" />
                          </div>
                        )}
                        {form.type === 'HOURLY' && (
                          <>
                            <div className="proles-input-group">
                              <label>Вид работы</label>
                              <select
                                value={form.workType}
                                onChange={(e) => setForm({ ...form, workType: e.target.value as typeof form.workType })}
                                className="input bg-white dark:bg-slate-900"
                              >
                                <option value="SHOREMONTAGE_RF">Шефмонтаж РФ</option>
                                <option value="SHOREMONTAGE_RB">Шефмонтаж РБ</option>
                                <option value="PRODUCTION">Производство</option>
                              </select>
                            </div>
                            <div className="proles-input-group">
                              <label>Ставка за час</label>
                              <input type="number" step="0.01" min="0" placeholder="0.00" value={form.ratePerHour} onChange={(e) => setForm({ ...form, ratePerHour: e.target.value })} className="input" />
                            </div>
                          </>
                        )}
                        {form.type === 'ROAD' && (
                          <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                            <label>Сумма за день дороги</label>
                            <input type="number" step="0.01" min="0" placeholder="0.00" value={form.amount} onChange={(e) => setForm({ ...form, amount: e.target.value })} className="input" />
                            <p className="text-xs text-slate-500 mt-1">Начисляется один раз за календарный день, если в табеле есть хотя бы одна запись с отметкой «Дорога».</p>
                          </div>
                        )}
                        {form.type === 'PIECE' && form.pieceUnit === 'FIXED' && (
                          <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                            <label>Сумма</label>
                            <input type="number" step="0.01" min="0" placeholder="0.00" value={form.amount} onChange={(e) => setForm({ ...form, amount: e.target.value })} className="input" />
                            <p className="text-xs text-slate-500 mt-1">Будет автоматически начислена как выполненная сделка за выбранный проект или подпроект.</p>
                          </div>
                        )}
                        {form.type === 'PIECE' && form.pieceUnit !== 'FIXED' && (
                          <>
                            <div className="proles-input-group">
                              <label>Формат сдельного компонента</label>
                              <select
                                value={form.pieceUnit}
                                onChange={(e) => setForm({ ...form, pieceUnit: e.target.value as 'ENTRY' | 'DAY' | 'FIXED' })}
                                className="input bg-white dark:bg-slate-900"
                              >
                                <option value="ENTRY">Старая оплата за запись</option>
                                <option value="DAY">Старая оплата за рабочий день</option>
                                <option value="FIXED">Фиксированная сумма</option>
                              </select>
                              <p className="text-xs text-slate-500 mt-1">Исторический формат компонента. Изменение его параметров не меняет прошлые расчёты.</p>
                            </div>
                            <div className="proles-input-group">
                              <label>Старая ставка за {form.pieceUnit === 'DAY' ? 'день' : 'единицу'}</label>
                              <input type="number" step="0.01" placeholder="0.00" value={form.ratePerUnit} onChange={(e) => setForm({ ...form, ratePerUnit: e.target.value })} className="input" />
                            </div>
                            <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                              <label>{form.pieceUnit === 'DAY' ? 'Минимальное количество рабочих дней' : 'Количество единиц'}</label>
                              <input type="number" min={form.pieceUnit === 'DAY' ? 1 : 0} step="1" placeholder="0" value={form.amount} onChange={(e) => setForm({ ...form, amount: e.target.value })} className="input" />
                              {form.pieceUnit === 'DAY' && <p className="text-xs text-slate-500 mt-1">Оплата начислится, когда в табеле будут часы минимум за указанное количество разных дней. Часы внутри дня не влияют на количество дней.</p>}
                            </div>
                          </>
                        )}
                        {(form.type === 'HOURLY' || (form.type === 'PIECE' && form.pieceUnit !== 'FIXED')) && (
                          <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                            <label>Фильтр по комментарию</label>
                            <input
                              type="text"
                              placeholder="Например: дорога, монтаж, переезд"
                              value={form.commentFilter}
                              onChange={(e) => setForm({ ...form, commentFilter: e.target.value })}
                              className="input"
                            />
                            <p className="text-xs text-slate-500 mt-1">Можно указать несколько слов через запятую. Достаточно совпадения с любым словом; поиск не зависит от регистра. Подходящие записи будут назначены этому компоненту раньше обычной ставки.</p>
                          </div>
                        )}
                        <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                          <label>Проект (опционально)</label>
                          <select value={form.projectId} onChange={(e) => setForm((current) => ({ ...current, projectId: e.target.value, subprojectId: '' }))} className="input bg-white dark:bg-slate-900">
                            <option value="">Без проекта</option>
                            {allProjects.filter(p => p.isActive).map(p => <option key={p.id} value={p.id}>{p.name}</option>)}
                          </select>
                        </div>
                        <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                          <label>Подпроект (опционально)</label>
                          <select value={form.subprojectId} onChange={(e) => setForm((current) => ({ ...current, subprojectId: e.target.value }))} disabled={!form.projectId || formSubprojects.length === 0} className="input bg-white dark:bg-slate-900 disabled:opacity-60">
                            <option value="">{!form.projectId ? 'Сначала выберите проект' : formSubprojects.length === 0 ? 'У проекта нет подпроектов' : 'Без подпроекта'}</option>
                            {formSubprojects.map((subproject) => <option key={subproject.id} value={subproject.id}>{subproject.name}</option>)}
                          </select>
                        </div>
                        <div className="proles-input-group">
                          <label>Действует с</label>
                          <input
                            type="date"
                            min={`${form.periodYear}-${String(form.periodMonth).padStart(2, '0')}-01`}
                            max={`${form.periodYear}-${String(form.periodMonth).padStart(2, '0')}-${String(new Date(form.periodYear, form.periodMonth, 0).getDate()).padStart(2, '0')}`}
                            value={form.effectiveFrom}
                            onChange={(e) => setForm(current => ({ ...current, effectiveFrom: e.target.value }))}
                            className="input"
                          />
                        </div>
                        <div className="proles-input-group">
                          <label>Действует до</label>
                          <input type="date" min={form.effectiveFrom} value={form.effectiveTo} onChange={(e) => setForm({ ...form, effectiveTo: e.target.value })} className="input" />
                        </div>
                        <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                          {form.type === 'HOURLY' || form.type === 'ROAD' ? (
                            <p className="text-xs text-indigo-600 dark:text-indigo-400">Почасовая ставка автоматически продлевается каждый месяц.</p>
                          ) : (
                            <label className="flex items-center gap-2">
                              <input type="checkbox" checked={form.renew} onChange={(e) => setForm({ ...form, renew: e.target.checked })} />
                              Продлевать автоматически каждый месяц
                            </label>
                          )}
                        </div>
                        <div className="proles-input-group" style={{ gridColumn: 'span 2' }}>
                          <label>Описание</label>
                          <input type="text" placeholder="Например: Ставка за выходные дни" value={form.description} onChange={(e) => setForm({ ...form, description: e.target.value })} className="input" />
                        </div>
                      </div>
                    </div>
                  </div>
                  <div className="proles-modal-footer">
                    <button onClick={() => setShowForm(false)} className="proles-btn-cancel">Отмена</button>
                    <button onClick={handleAddComponent} disabled={saving} className="proles-btn-save">
                      {saving ? '⏳...' : '💾 Сохранить'}
                    </button>
                  </div>
                </div>
              </div>,
              document.body
            )}


      {/* Tabs */}
      <div className="flex gap-1 bg-white rounded-xl p-1 border border-slate-200 w-fit">
        <button onClick={() => setTab('my')} className={`px-4 py-2 rounded-lg text-sm font-medium transition-all ${tab === 'my' ? 'bg-slate-900 text-white' : 'text-slate-600'}`}>
          👤 Моя зарплата
        </button>
        {canManageEmployeePayroll && (
          <button onClick={() => setTab('all')} className={`px-4 py-2 rounded-lg text-sm font-medium transition-all ${tab === 'all' ? 'bg-slate-900 text-white' : 'text-slate-600'}`}>
            👥 Все сотрудники
          </button>
        )}
      </div>

      {loading ? (
        <div className="flex justify-center py-20"><div className="animate-spin text-3xl">⏳</div></div>
      ) : tab === 'my' ? (
        <>
          {/* Калькулятор */}
          <div className="card p-6 bg-gradient-to-br from-emerald-50 to-green-50 border-emerald-200">
            <h3 className="font-bold text-slate-900 mb-4 flex items-center gap-2">
              <span className="w-1.5 h-5 bg-emerald-500 rounded-full"></span>
              Рассчитать зарплату
            </h3>
            <div className="flex flex-col sm:flex-row gap-3 items-start sm:items-end">
              <div className="space-y-1.5">
                <label className="text-xs font-medium text-slate-600">Год</label>
                <input type="number" value={calcPeriod.year} onChange={(e) => setCalcPeriod({ ...calcPeriod, year: parseInt(e.target.value) })} className="input w-32" />
              </div>
              <div className="space-y-1.5">
                <label className="text-xs font-medium text-slate-600">Месяц</label>
                <select value={calcPeriod.month} onChange={(e) => setCalcPeriod({ ...calcPeriod, month: parseInt(e.target.value) })} className="input w-40 bg-white">
                  {Array.from({ length: 12 }, (_, i) => i + 1).map(m => (
                    <option key={m} value={m}>{monthName(m)}</option>
                  ))}
                </select>
              </div>
              <button onClick={handleCalculate} disabled={calculating} className="btn-primary px-6 py-2.5">
                {calculating ? '⏳ Расчёт...' : '🧮 Рассчитать'}
              </button>
            </div>

            {breakdown && (
              <>
                <div className="mt-6 grid grid-cols-2 md:grid-cols-5 gap-3 animate-fade-in">
                <div className="bg-white rounded-xl p-3 border border-blue-100">
                  <div className="text-[10px] text-blue-600 font-bold uppercase">Фикс</div>
                  <div className="text-lg font-bold text-blue-900">{formatMoney(breakdown.fixed)}</div>
                </div>
                <div className="bg-white rounded-xl p-3 border border-indigo-100">
                  <div className="text-[10px] text-indigo-600 font-bold uppercase">Почасовая</div>
                  <div className="text-lg font-bold text-indigo-900">{formatMoney(breakdown.hourly)}</div>
                </div>
                <div className="bg-white rounded-xl p-3 border border-orange-100">
                  <div className="text-[10px] text-orange-600 font-bold uppercase">Сдельная</div>
                  <div className="text-lg font-bold text-orange-900">{formatMoney(breakdown.piece)}</div>
                </div>
                <div className="bg-white rounded-xl p-3 border border-emerald-100">
                  <div className="text-[10px] text-emerald-600 font-bold uppercase">Бонус</div>
                  <div className="text-lg font-bold text-emerald-900">{formatMoney(breakdown.bonus)}</div>
                </div>
                <div className="bg-gradient-to-br from-emerald-500 to-green-500 rounded-xl p-3 text-white col-span-2 md:col-span-1">
                  <div className="text-[10px] font-bold uppercase opacity-90">Итого</div>
                  <div className="text-2xl font-black">{formatMoney(breakdown.total)}</div>
                </div>
                </div>
                <SalaryProjectBreakdown groups={breakdown.projectGroups} componentBreakdown={breakdown.componentBreakdown} />
              </>
            )}
          </div>

          {/* ═══════════ КОМПОНЕНТЫ ЗАРПЛАТЫ (с RBAC) ═══════════ */}
          <div>
            <div className="flex items-center justify-between mb-3">
              <h3 className="text-sm font-bold text-slate-900 dark:text-slate-100 flex items-center gap-2">
                <span className="w-1 h-4 bg-indigo-500 rounded-full"></span>
                Мои компоненты ({myComponents.length})
              </h3>
              {/* 🔐 Кнопка видна только при наличии права payroll.create */}
              {can('payroll', 'create') && (
                <div className="flex flex-wrap gap-2">
                  <button onClick={() => showForm ? setShowForm(false) : openNewComponent(user!.id, calcPeriod.year, calcPeriod.month)} className="btn-primary px-4 py-2 text-sm">
                    {showForm ? '✕' : '＋ Добавить'}
                  </button>
                  <button onClick={() => void handleCopyPreviousMonth(user!.id, calcPeriod.year, calcPeriod.month)} className="btn-outline px-3 py-2 text-sm">
                    Дополнить компонентами прошлого месяца
                  </button>
                </div>
              )}
            </div>

            {/* Список компонентов */}
            {myComponents.length === 0 ? (
              <div className="card p-8 text-center text-slate-400 dark:text-slate-500 border-dashed">
                <div className="text-4xl mb-2 opacity-50">💼</div>
                <p>Нет компонентов зарплаты</p>
                {!can('payroll', 'create') && <p className="text-xs mt-1">Нет прав на добавление</p>}
              </div>
            ) : (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                {myComponents.map(c => {
                  const cfg = COMPONENT_TYPES[c.type as keyof typeof COMPONENT_TYPES];
                  // 🔐 Редактирование/удаление: свои компоненты или при наличии прав
                  const canEdit = can('payroll', 'edit') || c.userId === user?.id;
                  const canDelete = can('payroll', 'delete') || c.userId === user?.id;
                  return (
                    <div key={c.id} className="card p-4 group hover:shadow-md transition-all">
                      <div className="flex items-start justify-between mb-2">
                        <span className={`px-2 py-0.5 rounded-full text-[10px] font-bold border ${cfg.color}`}>{cfg.label}</span>
                        <div className="flex gap-1">
                          {canEdit && (
                            <button onClick={() => handleEditComponent(c)} className="opacity-0 group-hover:opacity-100 text-blue-500 hover:text-blue-700 transition-opacity text-sm" title="Редактировать">✏️</button>
                          )}
                          {canDelete && (
                            <button onClick={() => handleDeleteComponent(c)} className="opacity-0 group-hover:opacity-100 text-red-500 hover:text-red-700 transition-opacity text-sm" title="Удалить">🗑</button>
                          )}
                        </div>
                      </div>
                      <div className={c.type === 'PIECE' && c.pieceUnit !== 'FIXED' ? "text-sm font-semibold text-slate-900 dark:text-slate-100" : "text-2xl font-bold text-slate-900 dark:text-slate-100"}>{c.type === 'ROAD'
                        ? `${formatMoney(c.amount)} / день`
                        : c.type === 'PIECE' && c.pieceUnit !== 'FIXED'
                          ? c.pieceUnit === 'DAY'
                            ? `Минимум рабочих дней: ${c.amount}`
                            : `Требуемых единиц: ${c.amount}`
                          : formatMoney(c.amount)}</div>
                      {c.type === 'HOURLY' && c.workType && (
                        <div className="mt-1 text-xs font-semibold text-indigo-700 dark:text-indigo-300">
                          {c.workType === 'SHOREMONTAGE_RF' ? 'Шефмонтаж РФ' : c.workType === 'SHOREMONTAGE_RB' ? 'Шефмонтаж РБ' : 'Производство'}
                        </div>
                      )}
                      {c.ratePerHour != null && c.ratePerHour > 0 && (
                        <div className="text-xs text-slate-500 dark:text-slate-400 mt-1">⏱ {formatMoney(c.ratePerHour)}/час</div>
                      )}
                      {c.pieceUnit !== 'FIXED' && c.ratePerUnit != null && c.ratePerUnit > 0 && (
                        <div className="text-xs text-slate-500 dark:text-slate-400 mt-1">🔨 {formatMoney(c.ratePerUnit)}/{c.pieceUnit === 'DAY' ? 'день' : 'ед.'}</div>
                      )}
                      {c.commentFilter && (
                        <div className="text-xs text-indigo-600 dark:text-indigo-400 mt-1">Фильтр: {c.commentFilter}</div>
                      )}
                      {(c.projectId || c.subprojectName) && (
                        <div className="text-xs font-semibold text-indigo-600 dark:text-indigo-400 mt-1">
                          {c.projectId ? `Проект: ${allProjects.find(project => project.id === c.projectId)?.name || 'Проект'}` : ''}
                          {c.projectId && c.subprojectName ? ' · ' : ''}
                          {c.subprojectName ? `Подпроект: ${c.subprojectName}` : ''}
                        </div>
                      )}
                      {c.description && <div className="text-xs text-slate-600 dark:text-slate-400 mt-1 truncate">{c.description}</div>}
                      <div className="text-[10px] text-slate-400 mt-2 pt-2 border-t border-slate-100 dark:border-slate-800">
                        {c.periodYear && c.periodMonth ? `${monthName(c.periodMonth)} ${c.periodYear}` : 'Старая непрерывная запись'} · С {formatDate(c.effectiveFrom)}{c.effectiveTo ? ` по ${formatDate(c.effectiveTo)}` : ''}
                        {c.type === 'HOURLY' || c.renew ? ' · Продлевается' : ''}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* История расчётов */}
          <div>
            <div className="flex items-center justify-between mb-3">
              <h3 className="text-sm font-bold text-slate-900 mb-3 flex items-center gap-2">
                <span className="w-1 h-4 bg-indigo-500 rounded-full"></span>
                История расчётов
              </h3>
              {myRecords.length > 0 && (
                <div className="flex gap-1">
                  <button
                      onClick={async () => {
                        try {
                          exportMySalaryToExcel(myRecords);
                        } catch (err) {
                          console.error(err);
                          alert('Ошибка формирования Excel');
                        }
                      }}
                      className="btn-ghost px-2 py-1 text-xs gap-1 text-emerald-600 dark:text-emerald-400"
                      title="Экспорт в Excel"
                    >
                      📊 XLS
                    </button>
                    <button
                      onClick={async () => {
                        try {
                          await exportMySalaryToPdf(myRecords);
                        } catch (err) {
                          console.error(err);
                          alert('Ошибка формирования PDF');
                        }
                      }}
                      className="btn-ghost px-2 py-1 text-xs gap-1 text-red-600 dark:text-red-400"
                      title="Экспорт в PDF"
                    >
                      📄 PDF
                    </button>
                </div>
              )}
            </div>
            {myRecords.length === 0 ? (
              <div className="card p-6 text-center text-slate-400 text-sm">Нет расчётов</div>
            ) : (
              <div className="space-y-2">
                {myRecords.map(r => (
                  <div key={r.id} className="card p-4 flex items-center justify-between">
                    <div>
                      <div className="font-bold text-slate-900">{monthName(r.month)} {r.year}</div>
                      <div className="text-xs text-slate-500">
                        Фикс: {formatMoney(r.fixed)} • Часы: {formatMoney(r.hourly)} • Сдельная: {formatMoney(r.piece)} • Бонус: {formatMoney(r.bonus)} • Штраф: −{formatMoney(r.penalty || 0)} • Удержано: −{formatMoney(r.withholding || 0)} • Погашено: +{formatMoney(r.withholdingRepayment || 0)}
                      </div>
                    </div>
                    <div className="text-right">
                      <div className="text-xl font-bold text-emerald-700">{formatMoney(r.total)}</div>
                      <span className={`text-[10px] px-2 py-0.5 rounded-full font-bold ${
                        r.status === 'paid' ? 'bg-green-100 text-green-700' :
                        r.status === 'approved' ? 'bg-blue-100 text-blue-700' :
                        'bg-slate-100 text-slate-700'
                      }`}>
                        {r.status === 'paid' ? '✓ Выплачено' : r.status === 'approved' ? '✓ Утверждено' : 'Черновик'}
                      </span>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        </>
      ) : (
        // ═══════════ АДМИН-ВКЛАДКА ═══════════
        <>
          {canManageEmployeePayroll && (
            <div className="card p-5 border-indigo-200 bg-gradient-to-br from-indigo-50/70 to-white dark:from-slate-900 dark:to-slate-900">
              <div className="flex flex-col gap-4">
                <div>
                  <h3 className="font-bold text-slate-900 dark:text-slate-100">👤 Зарплата сотрудника</h3>
                  <p className="text-xs text-slate-500 mt-1">Выберите сотрудника, настройте компоненты и сразу рассчитайте итоговую зарплату за месяц.</p>
                </div>
                <div className="grid grid-cols-1 lg:grid-cols-[minmax(0,1fr)_10rem_7rem] gap-3 items-end">
                  <div className="space-y-1.5 min-w-0">
                    <label className="text-xs font-medium text-slate-600">Сотрудник</label>
                    <select
                      value={selectedEmployeeId}
                      onChange={(e) => {
                        const employeeId = e.target.value;
                        setSelectedEmployeeId(employeeId);
                                          setWithholdingAmount('');
                        setRepaymentAmount('');
                        setAdjustmentComment('');
                        void loadEmployeeBalance(employeeId);
                      }}
                      className="input w-full min-w-0 max-w-full bg-white dark:bg-slate-900"
                    >
                      <option value="">Выберите сотрудника...</option>
                      {allUsers.map(u => <option key={u.id} value={u.id}>{u.name || `${u.lastName} ${u.firstName}`}{u.position ? ` — ${u.position}` : ''}</option>)}
                    </select>
                  </div>
                  <div className="space-y-1.5">
                    <label className="text-xs font-medium text-slate-600">Месяц расчёта</label>
                    <select value={exportPeriod.month} onChange={(e) => setExportPeriod({ ...exportPeriod, month: parseInt(e.target.value) })} className="input w-full bg-white dark:bg-slate-900">
                      {Array.from({ length: 12 }, (_, i) => i + 1).map(m => <option key={m} value={m}>{monthName(m)}</option>)}
                    </select>
                  </div>
                  <div className="space-y-1.5">
                    <label className="text-xs font-medium text-slate-600">Год</label>
                    <input type="number" value={exportPeriod.year} onChange={(e) => setExportPeriod({ ...exportPeriod, year: parseInt(e.target.value) })} className="input w-full" />
                  </div>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                  {can('payroll', 'create') && (
                    <>
                      <button disabled={!selectedEmployeeId} onClick={() => openNewComponent(selectedEmployeeId, exportPeriod.year, exportPeriod.month)} className="btn-primary px-4 py-2.5 whitespace-nowrap disabled:opacity-50">
                        ＋ Компонент
                      </button>
                      <button disabled={!selectedEmployeeId} onClick={() => void handleCopyPreviousMonth(selectedEmployeeId, exportPeriod.year, exportPeriod.month)} className="btn-outline px-3 py-2.5 whitespace-nowrap disabled:opacity-50">
                        Дополнить компонентами прошлого месяца
                      </button>
                    </>
                  )}
                  {can('payroll', 'create') && (
                    <button disabled={!selectedEmployeeId || calculating} onClick={handleCalculateEmployee} className="btn-primary px-5 py-2.5 whitespace-nowrap disabled:opacity-50 bg-emerald-600 hover:bg-emerald-700">
                      {calculating ? '⏳ Расчёт...' : '🧮 Рассчитать зарплату'}
                    </button>
                  )}
                </div>

                {selectedEmployeeId && (
                  <div className="border-t border-indigo-100 pt-4">
                    <div className="flex items-center justify-between mb-3">
                      <div>
                        <div className="font-semibold text-slate-900">{allUsers.find(u => u.id === selectedEmployeeId)?.name || 'Сотрудник'}</div>
                        <div className="text-xs text-slate-500">Компоненты зарплаты</div>
                      </div>
                      <span className="text-xs font-semibold text-indigo-700 bg-indigo-100 px-2 py-1 rounded-full">{employeeComponents.length} шт.</span>
                    </div>
                    {employeeLoading ? (
                      <div className="text-sm text-slate-400 py-4 text-center">Загрузка компонентов…</div>
                    ) : employeeComponents.length === 0 ? (
                      <div className="text-sm text-slate-400 py-5 text-center border border-dashed border-slate-200 rounded-xl">Компоненты ещё не настроены</div>
                    ) : (
                      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-3">
                        {employeeComponents.map(c => {
                          const cfg = COMPONENT_TYPES[c.type as keyof typeof COMPONENT_TYPES];
                          return (
                            <div key={c.id} className="rounded-xl border border-slate-200 bg-white p-3">
                              <div className="flex items-start justify-between gap-2">
                                <span className={`px-2 py-0.5 rounded-full text-[10px] font-bold border ${cfg?.color || 'bg-slate-100 text-slate-700 border-slate-200'}`}>{cfg?.label || c.type}</span>
                                <div className="flex gap-1">
                                  {can('payroll', 'create') && <button onClick={() => openApplyTo(c)} className="text-indigo-600 hover:text-indigo-800 text-[11px] font-semibold" title="Применить этот компонент к другим сотрудникам">Применить к</button>}
                                  {can('payroll', 'edit') && <button onClick={() => handleEditComponent(c)} className="text-blue-500 hover:text-blue-700 text-sm" title="Редактировать">✏️</button>}
                                  {can('payroll', 'delete') && <button onClick={() => handleDeleteComponent(c)} className="text-red-500 hover:text-red-700 text-sm" title="Удалить">🗑</button>}
                                </div>
                              </div>
                              <div className={c.type === 'PIECE' && c.pieceUnit !== 'FIXED' ? "text-sm font-semibold mt-2" : "text-lg font-bold mt-2"}>{c.type === 'ROAD'
                        ? `${formatMoney(c.amount)} / день`
                        : c.type === 'PIECE' && c.pieceUnit !== 'FIXED'
                          ? c.pieceUnit === 'DAY'
                            ? `Минимум рабочих дней: ${c.amount}`
                            : `Требуемых единиц: ${c.amount}`
                          : formatMoney(c.amount)}</div>
                              {c.type === 'HOURLY' && c.workType && <div className="mt-1 text-xs font-semibold text-indigo-700">{c.workType === 'SHOREMONTAGE_RF' ? 'Шефмонтаж РФ' : c.workType === 'SHOREMONTAGE_RB' ? 'Шефмонтаж РБ' : 'Производство'}</div>}
                              {c.ratePerHour != null && c.ratePerHour > 0 && <div className="text-xs text-slate-500">⏱ {formatMoney(c.ratePerHour)}/час</div>}
                              {c.pieceUnit !== 'FIXED' && c.ratePerUnit != null && c.ratePerUnit > 0 && <div className="text-xs text-slate-500">🔨 {formatMoney(c.ratePerUnit)}/{c.pieceUnit === 'DAY' ? 'день' : 'ед.'}</div>}
                              {c.commentFilter && <div className="text-xs text-indigo-600 mt-1">Фильтр: {c.commentFilter}</div>}
                              {(c.projectId || c.subprojectName) && (
                                <div className="text-xs font-semibold text-indigo-600 mt-1">
                                  {c.projectId ? `Проект: ${allProjects.find(project => project.id === c.projectId)?.name || 'Проект'}` : ''}
                                  {c.projectId && c.subprojectName ? ' · ' : ''}
                                  {c.subprojectName ? `Подпроект: ${c.subprojectName}` : ''}
                                </div>
                              )}
                              {c.description && <div className="text-xs text-slate-600 mt-1 truncate">{c.description}</div>}
                              <div className="text-[10px] text-slate-400 mt-1">
                                {c.periodYear && c.periodMonth ? `${monthName(c.periodMonth)} ${c.periodYear}` : 'Старая непрерывная запись'}
                                {c.type === 'HOURLY' || c.renew ? ' · Продлевается' : ''}
                              </div>
                            </div>
                          );
                        })}
                      </div>
                    )}

                    <div className="mt-4 grid grid-cols-1 lg:grid-cols-4 gap-3">
                      <div className="rounded-xl border border-amber-200 bg-amber-50 p-3 flex flex-col items-start">
                        <div className="text-xs font-bold uppercase text-amber-700">Баланс удержаний</div>
                        <div className="mt-1 text-2xl font-black text-amber-900">{formatMoney(employeeBalance?.balance || 0)}</div>
                        {isSuperAdmin && (
                          <button
                            type="button"
                            onClick={() => void handleResetEmployeeBalance()}
                            disabled={resettingBalance || !employeeBalance || Math.abs(employeeBalance.balance) < 0.005}
                            className="mt-2 rounded-lg border border-amber-300 bg-white px-3 py-1.5 text-xs font-semibold text-amber-800 hover:bg-amber-100 disabled:cursor-not-allowed disabled:opacity-40"
                          >
                            {resettingBalance ? 'Обнуление…' : 'Обнулить баланс'}
                          </button>
                        )}
                      </div>
                      <div className="proles-input-group">
                        <label>Удержать в баланс</label>
                        <input type="number" min="0" step="0.01" value={withholdingAmount} onChange={(e) => setWithholdingAmount(e.target.value)} className="input" placeholder="0.00" />
                      </div>
                      <div className="proles-input-group">
                        <label>Погасить из баланса</label>
                        <input type="number" min="0" step="0.01" max={employeeBalance?.balance || 0} value={repaymentAmount} onChange={(e) => setRepaymentAmount(e.target.value)} className="input" placeholder="0.00" />
                      </div>
                      <div className="proles-input-group">
                        <label>Комментарий</label>
                        <input type="text" value={adjustmentComment} onChange={(e) => setAdjustmentComment(e.target.value)} className="input" placeholder="Причина удержания" />
                      </div>
                    </div>

                    {employeeBalance && employeeBalance.transactions.length > 0 && (
                      <details className="mt-3 rounded-xl border border-slate-200 bg-white">
                        <summary className="cursor-pointer px-4 py-3 text-sm font-semibold">История баланса — {employeeBalance.transactions.length}</summary>
                        <div className="border-t border-slate-200 divide-y divide-slate-100">
                          {employeeBalance.transactions.map((tx) => (
                            <div key={tx.id} className="flex items-center justify-between gap-3 px-4 py-3 text-sm">
                              <div>
                                <div className="font-semibold">{tx.transactionType === 'WITHHOLDING' ? 'Удержание' : tx.transactionType === 'REPAYMENT' ? 'Погашение' : tx.transactionType === 'RESET' ? 'Обнуление баланса' : tx.transactionType === 'REVERSAL' ? 'Сторно операции' : tx.transactionType}</div>
                                <div className="text-xs text-slate-500">{tx.comment || 'Без комментария'} · {formatDateTimeExact(tx.createdAt)}</div>
                              </div>
                              <div className={`font-black ${tx.amount >= 0 ? 'text-amber-700' : 'text-emerald-700'}`}>{tx.amount >= 0 ? '+' : ''}{formatMoney(tx.amount)}</div>
                            </div>
                          ))}
                        </div>
                      </details>
                    )}

                  </div>
                )}
              </div>
            </div>
          )}

          <div className="card p-5">
            <h3 className="font-bold text-slate-900 dark:text-slate-100 mb-3">📊 Экспорт за период</h3>
            <div className="flex flex-col sm:flex-row gap-3 items-start sm:items-end">
              <input type="number" value={exportPeriod.year} onChange={(e) => setExportPeriod({ ...exportPeriod, year: parseInt(e.target.value) })} className="input w-32" />
              <select value={exportPeriod.month} onChange={(e) => setExportPeriod({ ...exportPeriod, month: parseInt(e.target.value) })} className="input w-40 bg-white dark:bg-slate-900">
                {Array.from({ length: 12 }, (_, i) => i + 1).map(m => <option key={m} value={m}>{monthName(m)}</option>)}
              </select>
              <button onClick={handleLoadExport} className="btn-primary px-5 py-2.5">📥 Загрузить данные</button>
            </div>

            {/* 🆕 Кнопки экспорта */}
            {exportData && (
              <div className="mt-4 pt-4 border-t border-slate-200 dark:border-slate-700 flex flex-wrap gap-2">
                <button
                  onClick={async () => {
                    try {
                      exportPayrollToExcel(exportData.employees, exportData.year, exportData.month);
                    } catch (err) {
                      console.error('Excel export failed:', err);
                      alert('Ошибка формирования Excel');
                    }
                  }}
                  className="btn-outline px-4 py-2 text-sm gap-2 border-emerald-300 text-emerald-700 dark:text-emerald-400 dark:border-emerald-700 hover:bg-emerald-50 dark:hover:bg-emerald-950/30"
                >
                  📊 Скачать Excel
                </button>
                <button
                  onClick={async () => {
                    try {
                      await exportPayrollToPdf(exportData.employees, exportData.year, exportData.month);
                    } catch (err) {
                      console.error('PDF export failed:', err);
                      alert('Ошибка формирования PDF');
                    }
                  }}
                  className="btn-outline px-4 py-2 text-sm gap-2 border-red-300 text-red-700 dark:text-red-400 dark:border-red-700 hover:bg-red-50 dark:hover:bg-red-950/30"
                >
                  📄 Скачать PDF
                </button>
                <div className="ml-auto text-xs text-slate-500 dark:text-slate-400 self-center">
                  💡 {exportData.employees.length} сотрудников в отчёте
                </div>
              </div>
            )}
          </div>

          {exportData && (
            <div className="card overflow-hidden">
              <div className="p-4 bg-slate-50 border-b border-slate-200 flex items-center justify-between">
                <h3 className="font-bold text-slate-900">
                  📋 {monthName(exportData.month)} {exportData.year} — {exportData.employees.length} сотрудников
                </h3>
                <div className="text-sm font-bold text-emerald-700">
                  Σ {formatMoney(exportData.employees.reduce((s, e) => s + e.salaryTotal, 0))}
                </div>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-sm">
                  <thead className="bg-slate-50 border-b border-slate-200">
                    <tr>
                      <th className="text-left p-3 font-semibold text-slate-600">Сотрудник</th>
                      <th className="text-right p-3 font-semibold text-slate-600">Часы</th>
                      <th className="text-right p-3 font-semibold text-slate-600">Дней</th>
                      <th className="text-right p-3 font-semibold text-slate-600">Зарплата</th>
                      <th className="text-right p-3 font-semibold text-slate-600">Расходы</th>
                      <th className="text-center p-3 font-semibold text-slate-600">Ком.</th>
                    </tr>
                  </thead>
                  <tbody>
                    {exportData.employees.map(emp => (
                      <tr key={emp.userId} className="border-b border-slate-100 hover:bg-slate-50">
                        <td className="p-3">
                          <div className="font-medium text-slate-900">{emp.name}</div>
                          <div className="text-xs text-slate-500">{emp.position}</div>
                        </td>
                        <td className="p-3 text-right tabular-nums">{emp.totalHours.toFixed(1)}</td>
                        <td className="p-3 text-right tabular-nums">{emp.workDays}</td>
                        <td className="p-3 text-right font-bold text-emerald-700 tabular-nums">{formatMoney(emp.salaryTotal)}</td>
                        <td className="p-3 text-right text-orange-600 tabular-nums">{formatMoney(emp.expensesTotal)}</td>
                        <td className="p-3 text-center">{emp.tripsCount}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          <div>
            <div className="flex flex-wrap items-end justify-between gap-2 mb-3">
              <h3 className="text-sm font-bold text-slate-900">📜 Все расчёты</h3>
              <span className="text-xs text-slate-500">История каждого расчёта и перерасчёта</span>
            </div>
            {calculationHistory.length === 0 ? (
              <div className="card p-6 text-center text-sm text-slate-400">
                Расчётов пока нет. После выполнения расчёта записи появятся здесь.
              </div>
            ) : (
              <div className="overflow-hidden rounded-xl border border-slate-200 dark:border-slate-700 divide-y divide-slate-100 dark:divide-slate-800">
                {sortedCalculationHistory.map((entry) => {
                  const salaryRecord = allRecords.find((record) => record.id === entry.salaryRecordId);
                  const isLatestCalculation = latestCalculationByRecordId.get(entry.salaryRecordId) === entry.id;
                  const isExpanded = expandedHistoryId === entry.id;
                  return (
                    <section key={entry.id} className="bg-white dark:bg-slate-900">
                      <div className="flex flex-col gap-3 px-3 py-3 sm:flex-row sm:items-center sm:justify-between sm:px-4">
                        <button
                          type="button"
                          onClick={() => setExpandedHistoryId(isExpanded ? null : entry.id)}
                          aria-expanded={isExpanded}
                          className="flex min-w-0 flex-1 items-center gap-3 text-left"
                        >
                          <span className="w-5 shrink-0 text-center text-slate-400">{isExpanded ? '⌄' : '›'}</span>
                          <span className="min-w-0">
                            <span className="flex flex-wrap items-center gap-x-2 gap-y-0.5">
                              <span className="font-semibold text-slate-900 dark:text-slate-100">{entry.employeeName}</span>
                              <span className="text-xs text-slate-500">{monthName(entry.month)} {entry.year}</span>
                            </span>
                            <span className="mt-0.5 block text-xs text-slate-500 dark:text-slate-400">
                              Рассчитал: {entry.calculatedByName} · {formatDateTimeExact(entry.createdAt)}
                            </span>
                          </span>
                        </button>
                        <div className="flex flex-wrap items-center justify-between gap-3 sm:justify-end">
                          <strong className="whitespace-nowrap text-base font-black tabular-nums text-emerald-700 dark:text-emerald-400">
                            {formatMoney(entry.total)}
                          </strong>
                          {can('payroll', 'edit') && salaryRecord?.status !== 'paid' && (
                            <button
                              disabled={!isLatestCalculation || !salaryRecord}
                              onClick={() => void handleUpdateStatus(entry.salaryRecordId, 'paid')}
                              className="rounded-lg bg-amber-500 px-3 py-1.5 text-xs font-bold text-white hover:bg-amber-600 disabled:cursor-not-allowed disabled:opacity-40 disabled:hover:bg-amber-500"
                              title={isLatestCalculation
                                ? 'Отметить этот актуальный расчёт как выплаченный'
                                : 'Эта версия заменена перерасчётом. Выплатить можно только последнюю версию.'}
                            >
                              💸 Выплатить
                            </button>
                          )}
                          {isLatestCalculation && salaryRecord?.status === 'paid' && (
                            <span className="whitespace-nowrap rounded-lg bg-emerald-100 px-2.5 py-1.5 text-xs font-semibold text-emerald-700">✓ Выплачено</span>
                          )}
                          {!isLatestCalculation && (
                            <span className="whitespace-nowrap text-[11px] text-slate-400" title="Эта версия заменена более поздним перерасчётом">Заменён перерасчётом</span>
                          )}
                          {isSuperAdmin && (
                            <button
                              onClick={() => void handleDeleteCalculationHistory(entry.id)}
                              className="text-red-600 hover:text-red-700 dark:text-red-400"
                              title="Удалить только запись из истории"
                              aria-label="Удалить запись из истории"
                            >
                              🗑
                            </button>
                          )}
                        </div>
                      </div>
                      {isExpanded && (
                        <PayrollCalculationHistoryDetails snapshot={entry.snapshot} />
                      )}
                    </section>
                  );
                })}
              </div>
            )}
          </div>
        </>
      )}
    </div>
  );
}

function SalaryProjectBreakdown({
  groups,
  componentBreakdown = [],
}: {
  groups: SalaryBreakdownResponse['projectGroups'];
  componentBreakdown?: SalaryBreakdownResponse['componentBreakdown'];
}) {
  const visible = groups || [];
  const pieces = componentBreakdown.filter(line => line.type === 'PIECE' && line.amount > 0);
  const roadLines = componentBreakdown.filter(line => line.type === 'ROAD' && line.amount > 0);
  if (!visible.length && !pieces.length && !roadLines.length) return null;

  return (
    <div className="mt-4 space-y-3">
      {visible.length > 0 && (
        <div className="rounded-xl border border-indigo-200 bg-indigo-50/50 overflow-hidden">
          <div className="px-4 py-3 border-b border-indigo-100">
            <div className="font-bold text-indigo-900">📐 Пояснение расчёта почасовой части</div>
            <div className="text-xs text-indigo-700 mt-0.5">Для часов проекта действует наиболее конкретная ставка: подпроект → проект → общая.</div>
          </div>
          <div className="p-3 space-y-2">
            {visible.map(group => {
          const lines = [
            ...group.entriesWithoutSubproject.map(entry => ({ ...entry, subprojectName: '' })),
            ...group.subprojects.flatMap(subproject => subproject.entries.map(entry => ({ ...entry, subprojectName: subproject.subprojectName }))),
          ];
          const aggregated = new Map<string, { subprojectName: string; workType: string | null | undefined; hours: number; rate: number; amount: number }>();
          lines.forEach(entry => {
            const key = entry.subprojectName + '|' + entry.hourlyCost + '|' + (entry.workType || '');
            const current = aggregated.get(key) || {
              subprojectName: entry.subprojectName,
              workType: entry.workType,
              hours: 0,
              rate: entry.hourlyCost,
              amount: 0,
            };
            current.hours += entry.hours;
            current.amount += entry.amount;
            aggregated.set(key, current);
          });
          return (
            <div key={group.projectId || group.projectName} className="rounded-xl border border-indigo-100 bg-white px-3 py-3">
              <div className="flex items-center justify-between gap-3">
                <div className="font-semibold text-slate-900">📁 {group.projectName}</div>
                <div className="text-sm font-black text-indigo-700">{formatMoney(group.amount)}</div>
              </div>
              <div className="mt-2 space-y-1.5">
                {Array.from(aggregated.values()).map(line => (
                  <div key={line.subprojectName + line.rate + (line.workType || '')} className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-indigo-50/70 px-3 py-2 text-sm">
                    <span className="text-slate-700">
                      {getHourlyWorkTypeLabel(line.workType) ? getHourlyWorkTypeLabel(line.workType) + ' · ' : ''}
                      {line.subprojectName ? line.subprojectName + ': ' : ''}{line.hours.toFixed(1)} ч × {formatMoney(line.rate)}/ч
                    </span>
                    <strong className="text-indigo-800">= {formatMoney(line.amount)}</strong>
                  </div>
                ))}
              </div>
            </div>
          );
            })}
          </div>
        </div>
      )}
      {roadLines.length > 0 && (
        <div className="rounded-xl border border-amber-200 bg-amber-50/70 overflow-hidden">
          <div className="border-b border-amber-100 px-4 py-3">
            <div className="font-bold text-amber-900">🚗 Дорога</div>
            <div className="mt-0.5 text-xs text-amber-800">Дневная ставка начисляется один раз за каждую дату с отметкой «Дорога».</div>
          </div>
          <div className="space-y-2 p-3">
            {roadLines.map((line) => (
              <div key={`${line.componentId}:${line.projectId}:${line.subprojectId || 'root'}`} className="flex items-center justify-between gap-3 rounded-lg border border-amber-100 bg-white px-3 py-2">
                <div className="min-w-0">
                  <div className="truncate text-sm font-semibold text-slate-800">
                    {line.projectName}{line.subprojectName ? ` / ${line.subprojectName}` : ''}
                  </div>
                  <div className="text-xs font-medium text-slate-700">
                    {line.units.toLocaleString('ru-RU')} дн. × {formatMoney(line.rate)}/день
                  </div>
                </div>
                <strong className="shrink-0 text-sm font-black text-amber-800">{formatMoney(line.amount)}</strong>
              </div>
            ))}
          </div>
        </div>
      )}

      {pieces.length > 0 && (
        <div className="rounded-xl border border-orange-200 bg-orange-50/70 overflow-hidden">
          <div className="border-b border-orange-100 px-4 py-3">
            <div className="font-bold text-orange-900">📦 Сдельные компоненты</div>
            <div className="mt-0.5 text-xs text-orange-800">Все новые сделки автоматически считаются выполненными.</div>
          </div>
          <div className="space-y-2 p-3">
            {pieces.map((line) => (
              <div key={`${line.componentId}:${line.projectId}:${line.subprojectId || "root"}`} className="flex items-center justify-between gap-3 rounded-lg border border-orange-100 bg-white px-3 py-2">
                <div className="min-w-0">
                  <div className="truncate text-sm font-semibold text-slate-800">
                    {line.projectName}{line.subprojectName ? ` / ${line.subprojectName}` : ''}
                  </div>
                  <div className="text-xs text-slate-500">
                    {line.unit === 'FIXED'
                      ? 'Выполнено автоматически'
                      : line.unit === 'DAY'
                        ? `${line.units.toLocaleString('ru-RU')} рабочих дней × ${formatMoney(line.rate)}`
                        : `${line.units.toLocaleString('ru-RU')} ед. × ${formatMoney(line.rate)}`}
                  </div>
                </div>
                <strong className="shrink-0 text-sm font-black text-orange-800">{formatMoney(line.amount)}</strong>
              </div>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
function PayrollCalculationHistoryDetails({ snapshot }: { snapshot?: SalaryBreakdownResponse | null }) {
  if (!snapshot) {
    return (
      <div className="border-t border-slate-100 bg-slate-50/70 px-4 py-3 text-xs text-slate-500 dark:border-slate-800 dark:bg-slate-950/40">
        Подробности этого старого расчёта не сохранялись. Доступны только сумма и дата.
      </div>
    );
  }

  const hourlyRows = snapshot.projectGroups.flatMap((group) => {
    const rows = [
      ...group.entriesWithoutSubproject.map((entry) => ({ ...entry, subprojectName: '' })),
      ...group.subprojects.flatMap((subproject) =>
        subproject.entries.map((entry) => ({ ...entry, subprojectName: subproject.subprojectName })),
      ),
    ];
    const grouped = new Map<string, {
      projectName: string;
      subprojectName: string;
      workType?: string | null;
      hours: number;
      rate: number;
      amount: number;
      comments: Set<string>;
    }>();
    rows.forEach((entry) => {
      const key = `${entry.subprojectName}|${entry.hourlyCost}|${entry.workType || ''}`;
      const current = grouped.get(key) || {
        projectName: group.projectName,
        subprojectName: entry.subprojectName,
        workType: entry.workType,
        hours: 0,
        rate: entry.hourlyCost,
        amount: 0,
        comments: new Set<string>(),
      };
      current.hours += entry.hours;
      current.amount += entry.amount;
      if (entry.comment?.trim()) current.comments.add(entry.comment.trim());
      grouped.set(key, current);
    });
    return Array.from(grouped.values()).filter((row) => row.hours > 0);
  });

  const pieceLines = snapshot.componentBreakdown.filter((line) => line.type === 'PIECE' && line.amount > 0);
  const roadLines = snapshot.componentBreakdown.filter((line) => line.type === 'ROAD' && line.amount > 0);
  const simpleComponents = snapshot.simpleComponents || [];
  const summaryParts = [
    Math.abs(snapshot.fixed) > 0.005 ? `Фикс ${formatMoney(snapshot.fixed)}` : null,
    Math.abs(snapshot.hourly) > 0.005 ? `Часы ${formatMoney(snapshot.hourly)}` : null,
    Math.abs(snapshot.piece) > 0.005 ? `Сдельная ${formatMoney(snapshot.piece)}` : null,
    Math.abs(snapshot.road || 0) > 0.005 ? `Дорога ${formatMoney(snapshot.road)}` : null,
    Math.abs(snapshot.bonus) > 0.005 ? `Бонус ${formatMoney(snapshot.bonus)}` : null,
    Math.abs(snapshot.penalty || 0) > 0.005 ? `Штраф −${formatMoney(snapshot.penalty)}` : null,
    Math.abs(snapshot.withholding || 0) > 0.005 ? `Удержано −${formatMoney(snapshot.withholding)}` : null,
    Math.abs(snapshot.withholdingRepayment || 0) > 0.005 ? `Погашено +${formatMoney(snapshot.withholdingRepayment)}` : null,
  ].filter((part): part is string => part !== null);

  return (
    <div className="border-t border-slate-200 bg-slate-100/80 px-4 py-4 dark:border-slate-700 dark:bg-slate-950/70">
      <div className="flex flex-wrap items-center gap-2 text-xs font-semibold text-slate-700 dark:text-slate-300">
        {summaryParts.map((part) => {
          const isNegative = part.startsWith('Штраф') || part.startsWith('Удержано');
          const isRoad = part.startsWith('Дорога');
          const isPositive = part.startsWith('Бонус') || part.startsWith('Погашено');
          return (
            <span
              key={part}
              className={`rounded-full border px-2.5 py-1 tabular-nums ${
                isNegative
                  ? 'border-rose-200 bg-rose-50 text-rose-800 dark:border-rose-900 dark:bg-rose-950/40 dark:text-rose-300'
                  : isRoad
                    ? 'border-amber-200 bg-amber-50 text-amber-800 dark:border-amber-900 dark:bg-amber-950/40 dark:text-amber-300'
                    : isPositive
                      ? 'border-emerald-200 bg-emerald-50 text-emerald-800 dark:border-emerald-900 dark:bg-emerald-950/40 dark:text-emerald-300'
                      : 'border-indigo-200 bg-indigo-50 text-indigo-800 dark:border-indigo-900 dark:bg-indigo-950/40 dark:text-indigo-300'
              }`}
            >
              {part}
            </span>
          );
        })}
        <span className="ml-auto text-sm font-black text-emerald-700 dark:text-emerald-400">
          Итого: {formatMoney(snapshot.total)}
        </span>
      </div>

      {hourlyRows.length > 0 && (
        <div className="mt-3">
          <div className="mb-1.5 text-[11px] font-bold uppercase tracking-wide text-indigo-700 dark:text-indigo-300">Почасовая часть</div>
          <div className="divide-y divide-slate-200 rounded-lg border border-slate-200 bg-white dark:divide-slate-800 dark:border-slate-700 dark:bg-slate-900">
            {hourlyRows.map((line, index) => (
              <div key={`${line.projectName}:${line.subprojectName}:${line.rate}:${index}`} className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 px-3 py-2 text-xs">
                <div className="min-w-0">
                  <div className="font-semibold text-slate-800 dark:text-slate-200">
                    {line.projectName}{line.subprojectName ? ` / ${line.subprojectName}` : ''}
                  </div>
                  <div className="font-medium text-indigo-700 dark:text-indigo-300">
                    {getHourlyWorkTypeLabel(line.workType) ? getHourlyWorkTypeLabel(line.workType) + ' · ' : ''}
                    {line.hours.toFixed(1)} ч × {formatMoney(line.rate)}/ч
                    {line.comments.size > 0 ? ` · ${Array.from(line.comments).slice(0, 2).join('; ')}${line.comments.size > 2 ? '…' : ''}` : ''}
                  </div>
                </div>
                <strong className="shrink-0 tabular-nums text-indigo-800 dark:text-indigo-300">{formatMoney(line.amount)}</strong>
              </div>
            ))}
          </div>
        </div>
      )}

      {roadLines.length > 0 && (
        <div className="mt-3">
          <div className="mb-1.5 text-[11px] font-bold uppercase tracking-wide text-amber-800 dark:text-amber-300">Дорога</div>
          <div className="divide-y divide-amber-100 rounded-lg border border-amber-200 bg-amber-50/60 dark:divide-amber-900 dark:border-amber-800 dark:bg-amber-950/20">
            {roadLines.map((line) => (
              <div key={`${line.componentId}:${line.projectId}:${line.subprojectId || 'root'}`} className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 px-3 py-2 text-xs">
                <div className="min-w-0">
                  <div className="font-semibold text-slate-800 dark:text-slate-100">
                    {line.projectName}{line.subprojectName ? ` / ${line.subprojectName}` : ''}
                  </div>
                  <div className="font-medium text-slate-700 dark:text-slate-300">
                    {line.units.toLocaleString('ru-RU')} дн. × {formatMoney(line.rate)}/день
                  </div>
                </div>
                <strong className="shrink-0 tabular-nums text-amber-800 dark:text-amber-300">{formatMoney(line.amount)}</strong>
              </div>
            ))}
          </div>
        </div>
      )}

      {pieceLines.length > 0 && (
        <div className="mt-3">
          <div className="mb-1.5 text-[11px] font-bold uppercase tracking-wide text-orange-700 dark:text-orange-300">Сдельные начисления</div>
          <div className="divide-y divide-slate-200 rounded-lg border border-slate-200 bg-white dark:divide-slate-800 dark:border-slate-700 dark:bg-slate-900">
            {pieceLines.map((line) => (
              <div key={`${line.componentId}:${line.projectId}:${line.subprojectId || 'root'}`} className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 px-3 py-2 text-xs">
                <div className="min-w-0">
                  <div className="font-semibold text-slate-800 dark:text-slate-200">
                    {line.projectName}{line.subprojectName ? ` / ${line.subprojectName}` : ''}
                    {line.description ? ` · ${line.description}` : ''}
                  </div>
                  <div className="font-medium text-slate-700 dark:text-slate-300">
                    {line.unit === 'FIXED'
                      ? 'Фиксированная сумма'
                      : line.unit === 'DAY'
                        ? `${line.units.toLocaleString('ru-RU')} дн. × ${formatMoney(line.rate)}/день`
                        : `${line.units.toLocaleString('ru-RU')} ед. × ${formatMoney(line.rate)}/ед.`}
                  </div>
                </div>
                <strong className="shrink-0 tabular-nums text-orange-800 dark:text-orange-300">{formatMoney(line.amount)}</strong>
              </div>
            ))}
          </div>
        </div>
      )}

      {simpleComponents.length > 0 && (
        <div className="mt-3">
          <div className="mb-1.5 text-[11px] font-bold uppercase tracking-wide text-slate-700 dark:text-slate-200">Фиксированные начисления и удержания</div>
          <div className="divide-y divide-slate-200 rounded-lg border border-slate-200 bg-white dark:divide-slate-800 dark:border-slate-700 dark:bg-slate-900">
            {simpleComponents.map((line) => (
              <div key={line.componentId} className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 px-3 py-2 text-xs">
                <div className="min-w-0">
                  <div className="font-semibold text-slate-800 dark:text-slate-200">
                    {line.type === 'FIXED' ? 'Фиксированная' : line.type === 'BONUS' ? 'Бонус' : 'Штраф'}
                    {line.description ? ` · ${line.description}` : ''}
                  </div>
                  <div className="font-medium text-slate-700 dark:text-slate-300">
                    {line.projectName}{line.subprojectName ? ` / ${line.subprojectName}` : ''}
                  </div>
                </div>
                <strong className={`shrink-0 tabular-nums ${line.type === 'PENALTY' ? 'text-red-700 dark:text-red-400' : line.type === 'BONUS' ? 'text-emerald-700 dark:text-emerald-400' : 'text-indigo-800 dark:text-indigo-300'}`}>
                  {line.type === 'PENALTY' ? '−' : ''}{formatMoney(line.amount)}
                </strong>
              </div>
            ))}
          </div>
        </div>
      )}

      {(Math.abs(snapshot.withholding || 0) > 0.005 || Math.abs(snapshot.withholdingRepayment || 0) > 0.005) && (
        <div className="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-xs font-semibold text-slate-700 dark:text-slate-300">
          {Math.abs(snapshot.withholding || 0) > 0.005 && <span className="text-rose-700 dark:text-rose-400">Предварительное удержание: −{formatMoney(snapshot.withholding)}</span>}
          {Math.abs(snapshot.withholdingRepayment || 0) > 0.005 && <span className="text-emerald-700 dark:text-emerald-400">Предварительное погашение: +{formatMoney(snapshot.withholdingRepayment)}</span>}
        </div>
      )}
      {Math.abs(snapshot.balance || 0) > 0.005 && (
        <div className="mt-2 text-xs font-semibold text-amber-700 dark:text-amber-400">
          Баланс до выплаты: {formatMoney(snapshot.balance)}
        </div>
      )}
      {snapshot.adjustmentComment?.trim() && (
        <div className="mt-2 text-xs text-slate-500">
          Комментарий к расчёту: {snapshot.adjustmentComment}
        </div>
      )}
    </div>
  );
}
