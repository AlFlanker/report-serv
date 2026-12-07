import { Component, input, model } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { NzInputModule } from 'ng-zorro-antd/input';
import { NzSelectModule } from 'ng-zorro-antd/select';
import { CatalogField, FieldValue, FieldValues } from './source-report';

@Component({
  selector: 'app-catalog-fields',
  imports: [FormsModule, NzInputModule, NzSelectModule],
  template: `
    <div class="fields">
      @for (field of fields(); track field.key) {
        <div class="field" [attr.data-testid]="'field-' + field.key">
          <label [for]="prefix() + field.key">{{ field.label }} @if (field.required) { <span aria-hidden="true">*</span> }</label>
          @if (field.type === 'select' || field.type === 'boolean') {
            <nz-select [nzId]="prefix() + field.key" [nzShowSearch]="true" [nzAllowClear]="!field.required"
                [nzPlaceHolder]="field.hasSqlDefault ? 'По умолчанию' : 'Выберите значение'" [nzDisabled]="disabled() || explicitNull(field)"
                [ngModel]="values()[field.key]" (ngModelChange)="set(field, $event)">
              @if (field.type === 'boolean') {
                <nz-option [nzValue]="true" nzLabel="Да" /><nz-option [nzValue]="false" nzLabel="Нет" />
              } @else {
                @for (option of field.options; track option.value) { <nz-option [nzValue]="option.value" [nzLabel]="option.label" /> }
              }
            </nz-select>
          } @else {
            <input nz-input [attr.placeholder]="field.hasSqlDefault ? 'По умолчанию' : null" [id]="prefix() + field.key" [type]="field.type === 'date' ? 'date' : 'text'"
              [attr.inputmode]="field.type === 'decimal' || field.type === 'numeric' ? 'decimal' : field.type === 'integer' || field.type === 'bigint' ? 'numeric' : null"
              [disabled]="disabled() || explicitNull(field)" [ngModel]="values()[field.key] ?? ''" (ngModelChange)="set(field, $event)" />
          }
          @if (field.help) { <small>{{ field.help }}</small> }
          @if (field.nullable !== false && !field.required && field.hasSqlDefault) {
            <label class="null-choice"><input type="checkbox" [disabled]="disabled()" [checked]="explicitNull(field)" (change)="toggleNull(field)" /> Передать NULL</label>
          }
        </div>
      }
    </div>`,
  styles: [`
    .fields { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(230px,100%),1fr));gap:18px 22px; }
    .field { display:flex; flex-direction:column; gap:7px; min-width:0 }
    label {font-weight:500;font-size:13px} label span {color:#ae3943}
    nz-select,input {width:100%} small,.null-choice {color:var(--secondary);font-size:12px}
    .null-choice {display:flex;align-items:center;gap:6px;font-weight:400} .null-choice input {width:auto}
  `],
})
export class CatalogFieldsComponent {
  readonly fields = input.required<CatalogField[]>();
  readonly values = model.required<FieldValues>();
  readonly prefix = input('parameter-');
  readonly disabled = input(false);
  explicitNull(field: CatalogField): boolean { return this.values()[field.key] === null; }
  set(field: CatalogField, value: FieldValue | undefined): void {
    const next = { ...this.values() };
    if (value == null || value === '') delete next[field.key];
    else next[field.key] = field.type === 'decimal' && typeof value === 'string' ? value.replace(',', '.') : value;
    this.values.set(next);
  }
  toggleNull(field: CatalogField): void {
    if (this.explicitNull(field)) this.set(field, undefined);
    else this.values.set({ ...this.values(), [field.key]: null });
  }
}
