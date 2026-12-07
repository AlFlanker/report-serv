import { Component, DestroyRef, ElementRef, HostListener, computed, inject, output, signal, viewChild } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { FormControl, FormsModule, ReactiveFormsModule } from '@angular/forms';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { finalize, Observable, Subscription, switchMap, takeWhile, timer } from 'rxjs';
import { NzAlertModule } from 'ng-zorro-antd/alert';
import { NzButtonModule } from 'ng-zorro-antd/button';
import { NzInputModule } from 'ng-zorro-antd/input';
import { CatalogFieldsComponent } from './catalog-fields.component';
import { ReportJob } from './models';
import { CatalogField, FieldRule, FieldValues, fieldDefaults, validateFieldErrors } from './source-report';
import { StatusBadgeComponent } from './status-badge.component';

interface ReportVersion {
  id: string; source: string; reportKey: string; version: number; revision: number;
  name: string; description: string; status: 'draft' | 'published' | 'retired';
  nightOnly: boolean; rules?: FieldRule[]; fields: CatalogField[]; testParameters?: FieldValues;
  functionName: string; columns: {key: string; label: string}[];
}
interface Library { items: ReportVersion[]; canTest: boolean; canPublish: boolean; unavailableSources: string[]; }
interface EligibleTrial { id: number; completedAt: string; ownerId: string; rowCount: number; }
interface Diff { label: string; before: string; after: string; }

@Component({
  selector: 'app-report-library',
  imports: [FormsModule, ReactiveFormsModule, NzAlertModule, NzButtonModule, NzInputModule, CatalogFieldsComponent, StatusBadgeComponent],
  templateUrl: './report-library.component.html', styleUrl: './report-library.component.css',
})
export class ReportLibraryComponent {
  readonly catalogChanged = output<void>();
  readonly viewJob = output<ReportJob>();
  readonly downloadJob = output<ReportJob>();
  private readonly http = inject(HttpClient);
  private readonly destroyRef = inject(DestroyRef);
  private watch?: Subscription;
  private trialListRequest?: Subscription;
  readonly selectedVersion = new FormControl('');
  private readonly leaveDialog = viewChild.required<ElementRef<HTMLDialogElement>>('leaveDialog');
  readonly versionQuery = signal('');
  readonly visibleVersions = computed(() => {
    const query = this.versionQuery().trim().toLocaleLowerCase('ru');
    const versions = this.library()?.items ?? [];
    return versions.filter(item => item === this.current() || this.versionLabel(item).toLocaleLowerCase('ru').includes(query));
  });
  readonly leaveAction = signal<(() => void) | null>(null);
  readonly savingDraft = signal(false);
  readonly eligibleTrials = signal<EligibleTrial[]>([]);
  readonly trialsLoading = signal(false);
  readonly trialsError = signal('');
  readonly selectedTrialId = signal<number | null>(null);
  private readonly timeFormat = new Intl.DateTimeFormat('ru-RU', {
    timeZone: 'Europe/Moscow', dateStyle: 'short', timeStyle: 'short',
  });
  readonly library = signal<Library | null>(null);
  readonly current = signal<ReportVersion | null>(null);
  readonly trialValues = signal<FieldValues>({});
  readonly trial = signal<ReportJob | null>(null);
  readonly trialErrors = signal<Record<string, string>>({});
  readonly publishError = signal('');
  private trialAttempted = false;
  readonly changes = signal<Diff[] | null>(null);
  readonly busy = signal(false);
  readonly error = signal('');
  readonly message = signal('');
  readonly states = { draft: 'Черновик', published: 'Опубликована', retired: 'В архиве' };
  edit: ReportVersion | null = null;
  constructor() {
    this.selectedVersion.valueChanges.pipe(takeUntilDestroyed()).subscribe(key => {
      const current = this.current();
      if (!current || !key || key === this.key(current)) return;
      // Keep the original selection visible until the pending navigation is confirmed.
      this.selectedVersion.setValue(this.key(current), {emitEvent: false});
      this.beforeLeave(() => this.selectByKey(key));
    });
    this.load();
  }
  key(item: ReportVersion): string { return `${item.id}@${item.version}`; }
  versionLabel(item: ReportVersion): string {
    return `${item.name} · ${item.source} · v${item.version} · ${this.states[item.status]}`;
  }
  nullableFields(fields: CatalogField[]): CatalogField[] {
    return fields.filter(field => field.hasSqlDefault && !field.required && field.nullable !== false);
  }
  private path(item: ReportVersion): string {
    return `/api/report-definitions/${encodeURIComponent(item.source)}/${encodeURIComponent(item.reportKey)}/${item.version}`;
  }
  private recordKey(item: ReportVersion): string { return `report-serv:trial:${this.key(item)}:${item.revision}`; }
  private request<T>(call: Observable<T>, success: (result: T) => void, onError?: (err: HttpErrorResponse) => void): void {
    if (this.busy()) return;
    this.busy.set(true); this.error.set(''); this.message.set('');
    call.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: result => { this.busy.set(false); success(result); },
      error: (err: HttpErrorResponse) => {
        this.busy.set(false); this.error.set(err.error?.error?.message ?? 'Не удалось выполнить запрос к каталогу.');
        onError?.(err);
      },
    });
  }
  refresh(): void {
    const current = this.current();
    this.beforeLeave(() => this.load(current ? this.key(current) : undefined));
  }
  private load(preferred?: string): void {
    this.request(this.http.get<Library>('/api/report-definitions'), data => {
      this.library.set(data);
      const item = data.items.find(row => this.key(row) === preferred) ?? data.items[0];
      if (item) this.select(item);
      else {
        this.watch?.unsubscribe();
        this.trialListRequest?.unsubscribe();
        this.current.set(null);
        this.edit = null;
      }
    });
  }
  selectByKey(key: string): void {
    const item = this.library()?.items.find(row => this.key(row) === key);
    if (item) { this.message.set(''); this.error.set(''); this.select(item); }
  }
  private select(item: ReportVersion): void {
    this.watch?.unsubscribe();
    this.trialListRequest?.unsubscribe();
    this.current.set(item); this.edit = structuredClone(item);
    this.selectedVersion.setValue(this.key(item), {emitEvent: false});
    this.eligibleTrials.set([]);
    this.selectedTrialId.set(null);
    this.trialsLoading.set(false);
    this.trialsError.set('');
    this.changes.set(null); this.trial.set(null);
    this.trialAttempted = false;
    this.trialErrors.set({});
    this.publishError.set('');
    this.trialValues.set({ ...fieldDefaults(item.fields), ...item.testParameters });
    if (item.status === 'draft') {
      const watched = Number(sessionStorage.getItem(this.recordKey(item)));
      if (watched && this.library()?.canTest) this.watchJob(watched);
      if (this.library()?.canPublish) this.loadTrials(item);
    }
  }
  private replace(item: ReportVersion): void {
    this.library.update(data => data && ({ ...data, items: [...data.items.filter(row => this.key(row) !== this.key(item)), item] }));
    this.select(item);
  }
  dirty(): boolean { return JSON.stringify(this.current()) !== JSON.stringify(this.edit); }
  @HostListener('window:beforeunload', ['$event'])
  protectReload(event: BeforeUnloadEvent): void {
    if (this.dirty()) {
      event.preventDefault();
      event.returnValue = '';
    }
  }
  beforeLeave(action: () => void): void {
    if (this.savingDraft() || this.leaveAction()) return;
    if (this.dirty()) {
      this.error.set('');
      this.leaveAction.set(action);
      this.leaveDialog().nativeElement.showModal();
    } else action();
  }
  continueEditing(event?: Event): void {
    event?.preventDefault();
    if (!this.savingDraft()) {
      this.leaveDialog().nativeElement.close();
      this.leaveAction.set(null);
    }
  }
  finishLeave(save: boolean): void {
    const action = this.leaveAction();
    const item = this.current();
    if (!item || !action || this.savingDraft()) return;
    const leave = () => {
      this.leaveDialog().nativeElement.close();
      this.leaveAction.set(null);
      action();
    };
    if (save) this.save(item, leave);
    else {
      this.edit = structuredClone(item);
      leave();
    }
  }
  trialLabel(candidate: EligibleTrial): string {
    return `№${candidate.id} · ${this.timeFormat.format(new Date(candidate.completedAt))} МСК · ${candidate.ownerId} · строк: ${candidate.rowCount}`;
  }
  loadTrials(item: ReportVersion): void {
    const previous = this.selectedTrialId();
    this.trialListRequest?.unsubscribe();
    this.trialsLoading.set(true);
    this.trialsError.set('');
    this.trialListRequest = this.http.get<{items: EligibleTrial[]}>(this.path(item) + '/trials', {
      params: {revision: item.revision},
    }).pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: ({items}) => {
        this.eligibleTrials.set(items);
        this.selectedTrialId.set(items.some(row => row.id === previous) ? previous : items[0]?.id ?? null);
        this.trialsLoading.set(false);
      },
      error: (err: HttpErrorResponse) => {
        this.eligibleTrials.set([]);
        this.selectedTrialId.set(null);
        this.trialsLoading.set(false);
        this.trialsError.set(err.error?.error?.message ?? 'Не удалось загрузить пробные запуски.');
      },
    });
  }
  clone(item: ReportVersion): void {
    this.request(this.http.post<ReportVersion>(this.path(item) + '/clone', {}), draft => {
      this.replace(draft); this.message.set('Черновик готов к редактированию.');
    });
  }
  save(item: ReportVersion, afterSave?: () => void): void {
    if (!this.edit || this.busy()) return;
    const { name, description, fields, columns, nightOnly, revision, testParameters } = this.edit;
    if (!name.trim() || [...fields, ...columns].some(field => !field.label.trim())) { this.error.set('Заполните название отчёта и подписи полей.'); return; }
    this.savingDraft.set(true);
    const call = this.http.put<ReportVersion>(this.path(item), {name, description, fields, columns, nightOnly, revision, testParameters});
    this.request(call.pipe(finalize(() => this.savingDraft.set(false))), saved => {
      this.replace(saved);
      this.message.set('Изменения сохранены.');
      afterSave?.();
    });
  }
  setDefaults(values: FieldValues): void {
    if (!this.edit) return;
    for (const field of this.edit.fields) {
      if (Object.hasOwn(values, field.key)) field.default = values[field.key];
      else delete field.default;
    }
  }
  defaultsOf = fieldDefaults;
  diff(item: ReportVersion): void {
    this.request(this.http.get<{before: ReportVersion | null; after: ReportVersion}>(this.path(item) + '/diff'), result => {
      const lines: Diff[] = [];
      const add = (label: string, a: unknown, b: unknown) => {
        const format = (value: unknown) => value == null ? '—' : typeof value === 'object' ? JSON.stringify(value) : String(value);
        if (format(a) !== format(b)) lines.push({label, before: format(a), after: format(b)});
      };
      const {before, after} = result;
      add('Название', before?.name, after.name); add('Описание', before?.description, after.description);
      add('Ночной запуск', before?.nightOnly, after.nightOnly); add('Функция', before?.functionName, after.functionName);
      const keys = new Set([...(before?.fields ?? []), ...after.fields].map(field => field.key));
      for (const key of keys) {
        const a = before?.fields?.find(f => f.key === key), b = after.fields.find(f => f.key === key);
        if (!a || !b) { add('Поле ' + key, a?.label, b?.label); continue; }
        const title = 'Поле «' + key + '» · ';
        add(title + 'подпись', a.label, b.label);
        add(title + 'тип', a.type, b.type);
        add(title + 'начальное значение', a.default, b.default);
        add(title + 'обязательное', a.required, b.required);
        add(title + 'пустое значение', a.nullLabel, b.nullLabel);
        add(title + 'варианты', a.options?.map(o => o.label).join(', '), b.options?.map(o => o.label).join(', '));
      }
      add('Колонки Excel', before?.columns?.map(c => c.label).join(', '), after.columns.map(c => c.label).join(', ')); add('Тестовые параметры', before?.testParameters, after.testParameters);
      this.changes.set(lines);
    });
  }
  setTrialValues(item: ReportVersion, values: FieldValues): void {
    this.trialValues.set(values);
    if (this.trialAttempted) this.trialErrors.set(validateFieldErrors(item.fields, values, item.rules));
  }
  private showTrialErrors(errors: Record<string, string>): boolean {
    this.trialErrors.set(errors);
    const first = Object.keys(errors)[0];
    if (!first) return false;
    document.getElementById('trial-' + first)?.focus();
    return true;
  }
  runTrial(item: ReportVersion): void {
    this.trialAttempted = true;
    if (this.showTrialErrors(validateFieldErrors(item.fields, this.trialValues(), item.rules))) return;
    const body = { reportId: item.id, definitionVersion: item.version, revision: item.revision, parameters: this.trialValues(), trial: true };
    this.request(this.http.post<ReportJob>('/api/jobs', body), job => {
      this.trial.set(job); sessionStorage.setItem(this.recordKey(item), String(job.id));
      this.watchJob(job.id);
    }, err => {
      if (this.showTrialErrors(err.error?.error?.fields ?? {})) this.error.set('');
    });
  }
  private watchJob(id: number): void {
    this.watch?.unsubscribe();
    this.watch = timer(0, 1800).pipe(
      switchMap(() => this.http.get<ReportJob>(`/api/jobs/${id}`)),
      takeWhile(job => job.status === 'queued' || job.status === 'running', true),
      takeUntilDestroyed(this.destroyRef),
    ).subscribe({
      next: job => {
        this.trial.set(job);
        const current = this.current();
        if (job.status === 'completed' && current?.status === 'draft' && this.library()?.canPublish) this.loadTrials(current);
      },
      error: () => this.error.set(`Не удалось обновить задание №${id}. Обновите каталог, чтобы повторить запрос.`),
    });
  }
  publish(item: ReportVersion): void {
    this.publishError.set('');
    const jobId = this.selectedTrialId();
    if (this.trialsLoading() || this.dirty() || !this.eligibleTrials().some(row => row.id === jobId)) return;
    this.request(this.http.post<ReportVersion>(this.path(item) + '/publish', { revision: item.revision, jobId }), published => {
      this.catalogChanged.emit(); this.load(this.key(published)); this.message.set('Версия опубликована и доступна в мастере отчётов.');
    }, () => {
      this.publishError.set(this.error());
      this.error.set('');
      this.loadTrials(item);
    });
  }
}
