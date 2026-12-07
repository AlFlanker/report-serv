import { randomUUID } from 'node:crypto';
import pg from 'pg';
import { test as base, expect } from '@playwright/test';

// Isolate authoring tests from the published examples and from other runs.
// The UI uses its normal API, PostgreSQL routine, Batch worker and S3 bucket.
const test = base.extend({
  draft: async ({}, use) => {
    const address = new URL(process.env.SOURCE_INVENTORY_URL);
    address.username = 'source_admin';
    address.password = process.env.POSTGRES_PASSWORD;
    const db = new pg.Client({ connectionString: address.toString() });
    const key = 'e2e_' + randomUUID().replaceAll('-', '');
    const name = 'Тестовый остаток ' + key;
    await db.connect();
    try {
      const created = await db.query(`
        INSERT INTO reporting.definitions(report_key, version, status, revision, function_name, metadata)
        SELECT $1, 1, 'draft', 1, function_name, metadata || jsonb_build_object('name', $2::text)
        FROM reporting.definitions WHERE report_key = 'summary' AND version = 1`, [key, name]);
      expect(created.rowCount).toBe(1);
      await use({ name, key });
    } finally {
      try { await db.query('DELETE FROM reporting.definitions WHERE report_key=$1', [key]); }
      finally { await db.end(); }
    }
  },
});

async function openDraft(page, name) {
  await page.goto('/');
  await page.getByRole('button', { name: 'Управление каталогом' }).click();
  await page.getByRole('combobox', { name: 'Отчёт и версия' }).selectOption({
    label: name + ' · inventory · v1 · Черновик',
  });
  await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();
}

test('черновик предлагает сохранить ввод при выходе и позволяет продолжить редактирование', async ({ page, draft }) => {
  await openDraft(page, draft.name);
  const title = page.getByLabel('Название', { exact: true });
  await title.fill(draft.name + ' изменён');
  await page.getByRole('button', { name: 'Мои задания', exact: true }).click();
  const confirmation = page.getByRole('dialog', { name: 'Сохранить изменения в черновике?' });
  await expect(confirmation).toBeVisible();
  await confirmation.getByRole('button', { name: 'Продолжить редактирование' }).click();
  await expect(title).toHaveValue(draft.name + ' изменён');
  await page.getByRole('button', { name: 'Мои задания', exact: true }).click();
  await confirmation.getByRole('button', { name: 'Сохранить и выйти' }).click();
  await expect(page.getByTestId('jobs-table')).toBeVisible();
  await openDraft(page, draft.name + ' изменён');
  await expect(title).toHaveValue(draft.name + ' изменён');
});

test('выбор успешной пробы переживает перезагрузку, редактирование требует новую пробу', async ({ page, draft }) => {
  test.setTimeout(90000);
  await openDraft(page, draft.name);
  const publish = page.getByRole('button', { name: 'Опубликовать версию' });
  await expect(publish).toBeDisabled();
  await page.getByRole('button', { name: 'Запустить проверку' }).click();
  await expect(page.getByRole('button', { name: 'Скачать пробный Excel' })).toBeVisible({ timeout: 25000 });
  await expect(publish).toBeEnabled();
  // A new tab with no sessionStorage must rediscover the candidate from the server.
  const second = await page.context().newPage();
  await openDraft(second, draft.name);
  const secondPublish = second.getByRole('button', { name: 'Опубликовать версию' });
  await expect(secondPublish).toBeEnabled();
  const newName = draft.name + ' v2';
  await second.getByLabel('Название', { exact: true }).fill(newName);
  await second.getByRole('button', { name: 'Сохранить изменения', exact: true }).click();
  await expect(second.getByRole('heading', { name: newName, exact: true })).toBeVisible();
  await expect(secondPublish).toBeDisabled();
  await second.getByRole('button', { name: 'Запустить проверку' }).click();
  await expect(secondPublish).toBeEnabled({ timeout: 25000 });
  await secondPublish.click();
  await expect(second.getByRole('button', { name: 'Создать черновик' })).toBeVisible();
  await second.getByTestId('new-report').click();
  await expect(second.getByTestId('report-choice-inventory:' + draft.key)).toContainText(newName);
});
