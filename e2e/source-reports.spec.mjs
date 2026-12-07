import { test, expect } from '@playwright/test';
import ExcelJS from 'exceljs';

async function submitAndDownload(page) {
  await page.getByTestId('start-report').click();
  const submitted = page.locator('tr.new-job');
  await expect(submitted).toHaveAttribute('data-testid', /^job-row-\d+$/);
  const jobId = (await submitted.getAttribute('data-testid')).slice('job-row-'.length);
  const button = page.getByTestId('job-download-' + jobId);
  await expect(button).toBeVisible({ timeout: 25000 });
  const downloadEvent = page.waitForEvent('download');
  await button.click();
  const workbook = new ExcelJS.Workbook();
  await workbook.xlsx.readFile(await (await downloadEvent).path());
  return workbook;
}

test('форма источника сохраняет фильтры, а Excel из S3 содержит контрольную операцию', async ({ page }) => {
  await page.goto('/');
  await page.getByTestId('new-report').click();
  await page.getByTestId('report-choice-operations:summary').click();
  await page.getByTestId('next-step').click();

  await page.locator('#parameter-from_date').fill('2026-11-01');
  await page.locator('#parameter-to_date').fill('2026-11-01');
  await page.getByRole('combobox', { name: 'Подразделение' }).selectOption({ label: '007 · Москва' });
  await page.getByRole('combobox', { name: 'Состояние операции' }).selectOption({ label: 'Проведена' });
  await page.locator('#parameter-min_amount').fill('0.00');
  const workbook = await submitAndDownload(page);
  const data = workbook.getWorksheet('Данные');
  expect(data.rowCount).toBe(2);
  expect(data.getRow(2).values).toEqual(expect.arrayContaining(['007', '100000000000000001', 1000.25]));
  expect(workbook.getWorksheet('Параметры').getColumn(2).values).toContain('007');
});

test('складской отчёт отбирает неактивный товар с нулевым остатком', async ({ page }) => {
  await page.goto('/');
  await page.getByTestId('new-report').click();
  await page.getByTestId('report-choice-inventory:summary').click();
  await page.getByTestId('next-step').click();
  await page.locator('#parameter-max_stock').fill('0');
  await page.getByRole('combobox', { name: 'Только активные позиции' }).selectOption({ label: 'Нет' });
  const workbook = await submitAndDownload(page);
  const sheet = workbook.getWorksheet('Данные');
  expect(sheet.rowCount).toBe(2);
  expect(sheet.getRow(2).values.slice(1)).toEqual(['000001', 'N', 'Товар 001', 0, false]);
});

test('мастер сохраняет ввод при возврате и ставит фокус на ошибочное поле', async ({ page }) => {
  await page.goto('/');
  await page.getByTestId('new-report').click();
  const search = page.locator('#wizard-report-search');
  await expect(search).toBeFocused();
  await search.fill('Свод по операциям');
  const choice = page.getByTestId('report-choice-operations:summary');
  await choice.click();
  await page.getByTestId('next-step').click();
  await expect(page.locator('#wizard-parameters-heading')).toBeFocused();

  const amount = page.getByRole('textbox', { name: 'Минимальная сумма, ₽' });
  const state = page.getByRole('combobox', { name: 'Состояние операции' });
  const allStates = state.getByRole('option', { name: /Все состояния|Явно указать пустое значение/ });
  await amount.fill('1350.50');
  const nullChoice = await allStates.getAttribute('value');
  await state.selectOption(nullChoice);
  await page.getByTestId('modal-back').click();
  await expect(choice.getByRole('radio')).toBeFocused();
  await page.getByTestId('next-step').click();
  await expect(amount).toHaveValue('1350.50');
  await expect(state).toHaveValue(nullChoice);

  const start = page.locator('#parameter-from_date');
  await start.fill('');
  await page.getByTestId('start-report').click();
  await expect(start).toBeFocused();
  await expect(start).toHaveAttribute('aria-invalid', 'true');
  await expect(page.locator('#parameter-from_date-error')).toBeVisible();
  await expect(start).toHaveAccessibleDescription(/.+/);
});
