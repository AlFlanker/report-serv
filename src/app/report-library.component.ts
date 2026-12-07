import { Component, DestroyRef, inject, output, signal } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Observable, Subscription, switchMap, takeWhile, timer } from 'rxjs';
import { NzAlertModule } from 'ng-zorro-antd/alert';
import { NzButtonModule } from 'ng-zorro-antd/button';
import { NzInputModule } from 'ng-zorro-antd/input';
import { NzSelectModule } from 'ng-zorro-antd/select';
import { CatalogFieldsComponent } from './catalog-fields.component';
import { ReportJob } from './models';
import { CatalogField, FieldRule, FieldValues, fieldDefaults, validateFields } from './source-report';
import { StatusBadgeComponent } from './status-badge.component';

interface ReportVersion {
  id: string; source: string; reportKey: string; version: number; revision: number;
  name: string; description: string; status: 'draft' | 'published' | 'retired';
  nightOnly: boolean; rules?: FieldRule[]; fields: CatalogField[]; testParameters?: FieldValues;
  functionName: string; columns: {key: string; label: string}[];
}
interface Library { items: ReportVersion[]; canTest: boolean; canPublish: boolean; unavailableSources: string[]; }
interface Diff { label: string; before: string; after: string; }

@Component({
  selector: 'app-report-library',
  imports: [FormsModule, NzAlertModule, NzButtonModule, NzInputModule, NzSelectModule, CatalogFieldsComponent, StatusBadgeComponent],
  templateUrl: './report-library.component.html', styleUrl: './report-library.component.css',
})
export class ReportLibraryComponent {
  readonly catalogChanged = output<void>();
  readonly viewJob = output<ReportJob>();
  readonly downloadJob = output<ReportJob>();
  private readonly http = inject(HttpClient);
  private readonly destroyRef = inject(DestroyRef);
  private watch?: Subscription;
  readonly library = signal<Library | null>(null);
  readonly current = signal<ReportVersion | null>(null);
  readonly trialValues = signal<FieldValues>({});
  readonly trial = signal<ReportJob | null>(null);
  readonly changes = signal<Diff[] | null>(null);
  readonly busy = signal(false);
  readonly error = signal('');
  readonly message = signal('');
  readonly states = { draft: 'Черновик', published: 'Опубликована', retired: 'В архиве' };
  edit: ReportVersion | null = null;
  trialId: number | null = null;

  constructor() { this.load(); }
  key(item: ReportVersion): string { return `${item.id}@${item.version}`; }
  private path(item: ReportVersion): string {
    return `/api/report-definitions/${encodeURIComponent(item.source)}/${encodeURIComponent(item.reportKey)}/${item.version}`;
  }
  private recordKey(item: ReportVersion): string { return `report-serv:trial:${this.key(item)}:${item.revision}`; }
  private request<T>(call: Observable<T>, success: (result: T) => void): void {
    if (this.busy()) return;
    this.busy.set(true); this.error.set(''); this.message.set('');
    call.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: result => { this.busy.set(false); success(result); },
      error: (err: HttpErrorResponse) => {
        this.busy.set(false); this.error.set(err.error?.error?.message ?? 'Не удалось выполнить запрос к каталогу.');
      },
    });
  }
  load(preferred?: string): void {
    this.request(this.http.get<Library>('/api/report-definitions'), data => {
      this.library.set(data);
      const item = data.items.find(row => this.key(row) === preferred) ?? data.items[0];
      if (item) this.select(item);
      else { this.current.set(null); this.edit = null; }
    });
  }
  selectByKey(key: string): void {
    const item = this.library()?.items.find(row => this.key(row) === key);
    if (item) { this.message.set(''); this.error.set(''); this.select(item); }
  }
  private select(item: ReportVersion): void {
    this.watch?.unsubscribe();
    this.current.set(item); this.edit = structuredClone(item);
    this.changes.set(null); this.trial.set(null);
    this.trialValues.set({ ...fieldDefaults(item.fields), ...item.testParameters });
    this.trialId = Number(sessionStorage.getItem(this.recordKey(item))) || null;
    if (this.trialId) this.watchJob(this.trialId);
  }
  private replace(item: ReportVersion): void {
    this.library.update(data => data && ({ ...data, items: [...data.items.filter(row => this.key(row) !== this.key(item)), item] }));
    this.select(item);
  }
  dirty(): boolean { return JSON.stringify(this.current()) !== JSON.stringify(this.edit); }
  clone(item: ReportVersion): void {
    this.request(this.http.post<ReportVersion>(this.path(item) + '/clone', {}), draft => {
      this.replace(draft); this.message.set('Черновик готов к редактированию.');
    });
  }
  save(item: ReportVersion): void {
    if (!this.edit) return;
    const { name, description, fields, columns, nightOnly, revision, testParameters } = this.edit;
    if (!name.trim() || [...fields, ...columns].some(field => !field.label.trim())) { this.error.set('Заполните название отчёта и подписи полей.'); return; }
    this.request(this.http.put<ReportVersion>(this.path(item), {name, description, fields, columns, nightOnly, revision, testParameters}), saved => {
      this.replace(saved); this.message.set('Изменения сохранены.');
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
        add(title + 'варианты', a.options?.map(o => o.label).join(', '), b.options?.map(o => o.label).join(', '));
      }
      add('Колонки Excel', before?.columns?.map(c => c.label).join(', '), after.columns.map(c => c.label).join(', ')); add('Тестовые параметры', before?.testParameters, after.testParameters);
      this.changes.set(lines);
    });
  }
  runTrial(item: ReportVersion): void {
    const validation = validateFields(item.fields, this.trialValues(), item.rules);
    if (validation) { this.error.set(validation); return; }
    const body = { reportId: item.id, definitionVersion: item.version, revision: item.revision, parameters: this.trialValues(), trial: true };
    this.request(this.http.post<ReportJob>('/api/jobs', body), job => {
      this.trial.set(job); this.trialId = job.id; sessionStorage.setItem(this.recordKey(item), String(job.id));
      this.watchJob(job.id);
    });
  }
  private watchJob(id: number): void {
    this.watch?.unsubscribe();
    this.watch = timer(0, 1800).pipe(
      switchMap(() => this.http.get<ReportJob>(`/api/jobs/${id}`)),
      takeWhile(job => job.status === 'queued' || job.status === 'running', true),
      takeUntilDestroyed(this.destroyRef),
    ).subscribe({
      next: job => this.trial.set(job),
      error: () => this.error.set(`Не удалось обновить задание №${id}. Обновите каталог, чтобы повторить запрос.`),
    });
  }
  publish(item: ReportVersion): void {
    this.request(this.http.post<ReportVersion>(this.path(item) + '/publish', { revision: item.revision, jobId: this.trialId }), published => {
      this.catalogChanged.emit(); this.load(this.key(published)); this.message.set('Версия опубликована и доступна в мастере отчётов.');
    });
  }
}
