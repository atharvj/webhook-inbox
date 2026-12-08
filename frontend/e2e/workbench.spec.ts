import { createHmac } from 'node:crypto';
import { mkdir } from 'node:fs/promises';
import { join } from 'node:path';
import { devices, expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import { signingKey } from './synthetic-key.mjs';

const testDestination = 'http://127.0.0.1:19192';

async function openCreate(page: Page) {
  await page.getByRole('button', { name: 'New endpoint' }).click();
  return page.getByRole('dialog', { name: 'Create endpoint' });
}

function inspection(page: Page) {
  return page.getByRole('article', { name: 'Event inspection' });
}

test('configures a destination, inspects requests, filters the inbox, and delivers a replay', async ({ page, request }) => {
  await page.goto('/');
  const dialog = await openCreate(page);
  await dialog.getByLabel('Endpoint name').fill('browser-payments');
  await dialog.getByLabel('Forwarding destination').fill('http://127.0.0.1:019192/ok');
  await dialog.getByRole('button', { name: 'Create endpoint' }).click();
  await expect(dialog.getByRole('alert')).toHaveText('Destination is not allowed');

  await dialog.getByLabel('Forwarding destination').fill(testDestination + '/ok');
  await dialog.getByRole('button', { name: 'Create endpoint' }).click();
  await expect(page.getByRole('heading', { name: 'browser-payments', exact: true })).toBeVisible();
  await expect(page.getByText('Forwarding enabled')).toBeVisible();

  const raw = '{"invoice":{"amount":9007199254740993,"currency":"usd"},"payment_method":"test"}';
  const response = await request.post('/hooks/browser-payments', {
    data: raw,
    headers: { 'Content-Type': 'application/json', 'X-Webhook-Event-Type': 'invoice.created',
      'X-Webhook-Event-Id': 'browser-001', Authorization: 'Bearer synthetic-browser-token' },
  });
  expect(response.status()).toBe(202);
  await expect(inspection(page).getByRole('heading', { name: 'invoice.created' })).toBeVisible();
  await expect(inspection(page).getByText('Delivered', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('204', { exact: true })).toBeVisible();
  await expect(inspection(page).getByLabel('Formatted JSON payload')).toContainText('9007199254740993');

  await inspection(page).getByRole('button', { name: /Headers/ }).click();
  await expect(inspection(page).getByText('x-webhook-event-id', { exact: true })).toBeVisible();
  await expect(inspection(page).locator('dd').getByText('browser-001')).toBeVisible();
  await expect(inspection(page).getByText('synthetic-browser-token')).toHaveCount(0);

  const inbox = page.getByRole('list', { name: 'Received events' });
  await page.getByRole('searchbox', { name: 'Search events' }).fill('unknown');
  await expect(page.getByText('No matching events')).toBeVisible();
  await page.getByRole('searchbox', { name: 'Search events' }).fill('INVOICE');
  await page.getByRole('combobox', { name: 'Delivery status' }).selectOption('DELIVERED');
  await expect(inbox.getByRole('button', { name: /invoice.created/ })).toBeVisible();

  const largeBody = JSON.stringify({ padding: 'x'.repeat(35_000), note: { message: 'formatted at scale' } });
  expect((await request.post('/hooks/browser-payments', {
    data: largeBody, headers: { 'Content-Type': 'application/json', 'X-Webhook-Event-Type': 'invoice.large' },
  })).status()).toBe(202);
  await inbox.getByRole('button', { name: /invoice.large/ }).click();
  const formatted = inspection(page).getByLabel('Formatted JSON payload');
  await expect(formatted).toContainText(/"note": \{\s+"message": "formatted at scale"/);
  await inspection(page).getByRole('button', { name: 'Raw', exact: true }).click();
  await expect(inspection(page).getByLabel('Raw JSON payload')).toHaveText(largeBody);

  await page.getByRole('button', { name: 'Configure' }).click();
  const configure = page.getByRole('dialog', { name: 'Configure endpoint' });
  await configure.getByLabel('Forwarding destination').fill(testDestination + '/retry');
  await configure.getByLabel('Maximum attempts').fill('2');
  await configure.getByRole('button', { name: 'Save changes' }).click();
  await expect(configure).toBeHidden();

  expect((await request.post('/hooks/browser-payments', { data: { test: true },
    headers: { 'X-Webhook-Event-Type': 'invoice.retry', 'X-Webhook-Event-Id': 'browser-002' } })).status()).toBe(202);
  await inbox.getByRole('button', { name: /invoice.retry/ }).click();
  await expect(inspection(page).getByText('Dead letter', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('500', { exact: true })).toHaveCount(2);
  await inspection(page).getByRole('button', { name: 'Replay event' }).click();
  await expect(inspection(page).getByText('Delivered', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('Run 2', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('204', { exact: true })).toBeVisible();
  await expect(inspection(page).getByRole('list', { name: 'Recorded attempts' }).getByRole('listitem')).toHaveCount(3);
});

test('runs the synthetic recovery demo and renders desktop and mobile inspection', async ({ page, browser }, testInfo) => {
  const browserErrors: string[] = [];
  page.on('pageerror', error => browserErrors.push(error.message));
  await page.goto('/');
  await page.getByRole('button', { name: 'Run synthetic demo' }).click();
  await expect(page.getByRole('heading', { name: 'Synthetic demo', exact: true })).toBeVisible();
  await expect(inspection(page).getByRole('heading', { name: 'invoice.payment_succeeded' })).toBeVisible();
  await expect(inspection(page).getByText('Retry scheduled', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('Delivered', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('503', { exact: true })).toHaveCount(2);
  await expect(inspection(page).getByText('200', { exact: true })).toBeVisible();
  const firstAttempt = inspection(page).getByRole('list', { name: 'Recorded attempts' }).getByRole('listitem').first();
  await firstAttempt.getByText('Response preview', { exact: true }).click();
  await expect(firstAttempt.getByText(/billing_worker_unavailable/)).toBeVisible();
  await firstAttempt.getByText('Response preview', { exact: true }).click();
  const endpointNavigation = page.getByRole('button', { name: 'Open endpoint navigation' });
  await endpointNavigation.click();
  const activeEndpoint = page.getByRole('navigation', { name: 'Endpoints' }).getByRole('button', { name: 'Synthetic demo' });
  await expect(activeEndpoint).toHaveAttribute('aria-current', 'page');
  await expect(activeEndpoint).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(endpointNavigation).toBeFocused();
  await page.getByRole('heading', { name: 'Synthetic demo', exact: true }).click();
  expect(browserErrors).toEqual([]);

  const directory = process.env.INBOX_SCREENSHOTS_DIR;
  if (directory) await mkdir(directory, { recursive: true });
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.evaluate(() => window.scrollTo(0, 0));
  const desktop = directory ? join(directory, 'desktop.png') : testInfo.outputPath('desktop.png');
  await page.screenshot({ path: desktop, fullPage: true, animations: 'disabled' });
  const capture = process.env.INBOX_DEMO_VIDEO;
  if (capture) {
    await page.waitForTimeout(1200);
    const video = page.video();
    await page.close();
    await video?.saveAs(capture);
  }

  const mobile = await browser.newContext({ ...devices['Pixel 7'] });
  try {
    const phone = await mobile.newPage();
    await phone.goto('http://127.0.0.1:18182/');
    await expect(inspection(phone).getByRole('heading', { name: 'invoice.payment_succeeded' })).toBeVisible();
    await expect(inspection(phone).getByText('Delivered', { exact: true })).toBeVisible();
    expect(await phone.evaluate(() => document.documentElement.scrollWidth)).toBe(await phone.evaluate(() => innerWidth));
    const path = directory ? join(directory, 'mobile.png') : testInfo.outputPath('mobile.png');
    await phone.screenshot({ path, fullPage: true, animations: 'disabled' });
    await phone.getByRole('button', { name: 'Open endpoint navigation' }).click();
    await expect(phone.getByRole('navigation', { name: 'Endpoints' })).toBeVisible();
    await phone.keyboard.press('Escape');
    await expect(phone.getByRole('navigation', { name: 'Endpoints' })).toBeHidden();
    await phone.getByRole('list', { name: 'Received events' }).getByRole('button', { name: /checkout.session.completed/ }).click();
    await expect(inspection(phone).getByRole('heading', { name: 'checkout.session.completed' })).toBeInViewport();
    await expect(inspection(phone).getByRole('button', { name: 'Replay event' })).toBeVisible();
  } finally {
    await mobile.close();
  }
});

test('rejects expired signatures and protects operator actions across loopback origins', async ({ page, request }) => {
  await page.goto('/');
  const dialog = await openCreate(page);
  await dialog.getByLabel('Endpoint name').fill('browser-signed');
  await dialog.getByLabel('Signature verification').selectOption('STANDARD');
  await dialog.getByRole('button', { name: 'Create endpoint' }).click();
  await expect(page.getByRole('heading', { name: 'browser-signed', exact: true })).toBeVisible();

  const raw = '{"synthetic":"signed"}';
  const sendSigned = (stamp: number, id: string) => {
    const signature = createHmac('sha256', signingKey).update(`${id}.${stamp}.${raw}`).digest('base64');
    return request.post('/hooks/browser-signed', { data: raw, headers: {
      'Content-Type': 'application/json', 'webhook-id': id, 'webhook-timestamp': String(stamp),
      'webhook-signature': 'v1,' + signature,
    } });
  };
  const now = Math.floor(Date.now() / 1000);
  expect((await sendSigned(now - 600, 'browser_expired')).status()).toBe(401);
  await expect(page.getByText('Waiting for a webhook')).toBeVisible();
  expect((await sendSigned(now, 'browser_valid')).status()).toBe(202);
  await expect(inspection(page).getByText('Captured', { exact: true })).toBeVisible();
  await inspection(page).getByRole('button', { name: /Headers/ }).click();
  await expect(inspection(page).getByText('webhook-timestamp', { exact: true })).toBeVisible();
  await expect(inspection(page).getByText('webhook-signature', { exact: true })).toHaveCount(0);

  const before = await (await request.get('/api/endpoints/_demo/events')).json();
  // Load a page on a different local port so Chromium supplies real cross-origin fetch metadata.
  await page.route(testDestination + '/origin', route => route.fulfill({ contentType: 'text/html', body: '<p>Test origin</p>' }));
  await page.goto(testDestination + '/origin');
  const blocked = await page.evaluate(async () => {
    try {
      await fetch('http://127.0.0.1:18182/api/demo', { method: 'POST' });
      return false;
    } catch {
      return true;
    }
  });
  expect(blocked).toBe(true);
  expect(await (await request.get('/api/endpoints/_demo/events')).json()).toEqual(before);
});
