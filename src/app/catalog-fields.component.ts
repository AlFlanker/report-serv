import { Component, input, model } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { NzInputModule } from 'ng-zorro-antd/input';
import { CatalogField, FieldValue, FieldValues } from './source-report';

@Component({
  selector: 'app-catalog-fields',
  imports: [FormsModule, NzInputModule],
  template: `
    <div class="fields">
      @for (field of fields(); track field.key) {
        @let id = prefix() + field.key;
        @let error = errors()[field.key];
        @let nullChoice = !field.required && field.nullable !== false && field.hasSqlDefault === true;
        <div class="field" [attr.data-testid]="'field-' + field.key">
          <label [for]="id">{{ field.label }} @if (field.required) { <span aria-hidden="true">*</span> }</label>
          @if (field.type === 'select' || field.type === 'boolean') {
            <select [id]="id" [required]="!!field.required" [disabled]="disabled()"
                [attr.aria-invalid]="error ? 'true' : null" [attr.aria-describedby]="descriptionIds(field, id)"
                [ngModel]="values()[field.key] === undefined ? '' : values()[field.key]" (ngModelChange)="set(field, $event)">
              <option value="" [disabled]="!!field.required">{{ field.hasSqlDefault ? 'По умолчанию' : 'Выберите значение' }}</option>
              @if (field.type === 'boolean') {
                <option [ngValue]="true">Да</option><option [ngValue]="false">Нет</option>
              } @else {
                @for (option of field.options; track option.value) { <option [ngValue]="option.value">{{ option.label }}</option> }
              }
              @if (nullChoice) { <option [ngValue]="null">{{ nullLabel(field) }}</option> }
            </select>
          } @else {
            <input nz-input [attr.placeholder]="field.hasSqlDefault ? 'По умолчанию' : null" [id]="id" [type]="field.type === 'date' ? 'date' : 'text'"
              [attr.inputmode]="field.type === 'decimal' || field.type === 'numeric' ? 'decimal' : field.type === 'integer' || field.type === 'bigint' ? 'numeric' : null"
              [required]="!!field.required" [attr.aria-invalid]="error ? 'true' : null" [attr.aria-describedby]="descriptionIds(field, id)"
              [disabled]="disabled() || (nullChoice && values()[field.key] === null)" [ngModel]="values()[field.key] ?? ''" (ngModelChange)="set(field, $event)" />
            @if (nullChoice) {
              <label class="null-choice"><input type="checkbox" [disabled]="disabled()" [checked]="values()[field.key] === null"
                (change)="toggleNull(field)" /> {{ nullLabel(field) }}</label>
            }
          }
          @if (field.help) { <small [id]="id + '-help'">{{ field.help }}</small> }
          @if (error) { <small [id]="id + '-error'" class="field-error">{{ error }}</small> }
        </div>
      }
    </div>`,
  styles: [`
    .fields { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(230px,100%),1fr));gap:18px 22px; }
    .field { display:flex; flex-direction:column; gap:7px; min-width:0 }
    label {font-weight:500;font-size:13px} label span {color:#ae3943}
    select,input {width:100%} small,.null-choice {color:var(--secondary);font-size:12px}
    select {min-height:40px;padding:8px 11px;border:1px solid var(--border);border-radius:4px;background:white;color:var(--text);font-size:13px}
    select:disabled {background:#f7f9fb;color:var(--secondary)}
    [aria-invalid=true] {border-color:#ac2b34} .field-error {color:#ac2b34}
    .null-choice {display:flex;align-items:center;gap:6px;font-weight:400} .null-choice input {width:auto}
  `],
})
export class CatalogFieldsComponent {
  readonly fields = input.required<CatalogField[]>();
  readonly values = model.required<FieldValues>();
  readonly prefix = input('parameter-');
  readonly disabled = input(false);
  readonly errors = input<Record<string, string>>({});

  descriptionIds(field: CatalogField, id: string): string | null {
    const ids = [];
    if (field.help) ids.push(id + '-help');
    if (this.errors()[field.key]) ids.push(id + '-error');
    return ids.join(' ') || null;
  }
  nullLabel(field: CatalogField): string {
    const label = typeof field.nullLabel === 'string' ? field.nullLabel.trim() : '';
    return label || `Явно указать пустое значение для поля «${field.label}»`;
  }
  set(field: CatalogField, value: FieldValue | undefined): void {
    const next = { ...this.values() };
    if (value === undefined || value === '') delete next[field.key];
    else next[field.key] = field.type === 'decimal' && typeof value === 'string' ? value.replace(',', '.') : value;
    this.values.set(next);
  }
  toggleNull(field: CatalogField): void {
    this.set(field, this.values()[field.key] === null ? undefined : null);
  }
}
