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
  for (const [field, choice] of [['department', /007/], ['operation_state', /Проведен/i]]) {
    await page.getByTestId('field-' + field).locator('nz-select').click();
    await page.locator('nz-option-item').filter({ hasText: choice }).click();
  }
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
  await page.getByTestId('field-active_only').locator('nz-select').click();
  await page.locator('nz-option-item').getByText('Нет', { exact: true }).click();
  const workbook = await submitAndDownload(page);
  const sheet = workbook.getWorksheet('Данные');
  expect(sheet.rowCount).toBe(2);
  expect(sheet.getRow(2).values.slice(1)).toEqual(['000001', 'N', 'Товар 001', 0, false]);
});
