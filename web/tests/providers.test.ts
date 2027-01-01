import assert from 'node:assert/strict';
import test from 'node:test';
import {
  EMAIL_PROVIDERS,
  MORE_EMAIL_PROVIDERS,
  PRIMARY_EMAIL_PROVIDERS,
  assembleEmail,
  getProviderById,
  resolveCanonicalProviderId,
  splitEmailForProvider,
} from '../src/providers.ts';
import { normalizeProviderId, PROVIDER_ORDER } from '../src/components/accountListUtils.ts';

test('unified 14-provider catalog stays synchronized with accountListUtils order and aliases', () => {
  assert.equal(EMAIL_PROVIDERS.length, 14);
  assert.deepEqual(
    EMAIL_PROVIDERS.map((p) => p.id),
    [...PROVIDER_ORDER]
  );
  assert.deepEqual(
    PRIMARY_EMAIL_PROVIDERS.map((p) => p.id),
    ['qq', '163', 'gmail', 'outlook', 'icloud', 'yahoo']
  );
  assert.deepEqual(
    MORE_EMAIL_PROVIDERS.map((p) => p.id),
    ['m365_edu', 'aliyun', 'exmail_qq', 'qiye_163', 'feishu', 'sina', 'carrier', 'custom']
  );

  // Legacy & synonym alias resolution
  assert.equal(resolveCanonicalProviderId('126'), '163');
  assert.equal(resolveCanonicalProviderId('139'), 'carrier');
  assert.equal(resolveCanonicalProviderId('189'), 'carrier');
  assert.equal(resolveCanonicalProviderId('tencent_exmail'), 'exmail_qq');
  assert.equal(resolveCanonicalProviderId('qiye163'), 'qiye_163');
  assert.equal(resolveCanonicalProviderId('netease_qiye'), 'qiye_163');
  assert.equal(resolveCanonicalProviderId('163_qiye'), 'qiye_163');
  assert.equal(resolveCanonicalProviderId('netease_exmail'), 'qiye_163');
  assert.equal(normalizeProviderId('126'), '163');
  assert.equal(normalizeProviderId('189'), 'carrier');
  assert.equal(normalizeProviderId('netease_qiye'), 'qiye_163');
  assert.equal(normalizeProviderId('unknown-provider'), 'custom');
});

test('multi-domain split and assemble handle NetEase, Carrier, iCloud, Yahoo, and Aliyun personal/enterprise', () => {
  const netease = getProviderById('163');
  const s126 = splitEmailForProvider('alice@126.com', netease);
  assert.equal(s126.matched, true);
  assert.equal(s126.localPart, 'alice');
  assert.equal(netease.domains[s126.domainIdx].imapHost, 'imap.126.com');
  assert.equal(assembleEmail('alice', netease, s126.domainIdx), 'alice@126.com');

  const carrier = getProviderById('carrier');
  const s189 = splitEmailForProvider('13800001111@189.cn', carrier);
  assert.equal(s189.matched, true);
  assert.equal(carrier.domains[s189.domainIdx].imapHost, 'imap.189.cn');
  assert.equal(assembleEmail('13800001111', carrier, 0), '13800001111@139.com');
  assert.equal(assembleEmail('13800001111', carrier, 1), '13800001111@189.cn');

  // Aliyun personal vs enterprise custom domain
  const aliyun = getProviderById('aliyun');
  const aliPersonal = splitEmailForProvider('bob@aliyun.com', aliyun);
  assert.equal(aliPersonal.matched, true);
  assert.equal(aliPersonal.localPart, 'bob');
  assert.equal(aliyun.domains[aliPersonal.domainIdx].imapHost, 'imap.aliyun.com');
  assert.equal(assembleEmail('bob', aliyun, aliPersonal.domainIdx), 'bob@aliyun.com');

  const aliEnt = splitEmailForProvider('bob@acme.cn', aliyun);
  assert.equal(aliEnt.matched, true);
  assert.equal(aliEnt.localPart, 'bob@acme.cn');
  assert.equal(aliyun.domains[aliEnt.domainIdx].freeEmail, true);
  assert.equal(aliyun.domains[aliEnt.domainIdx].imapHost, 'imap.qiye.aliyun.com');
  assert.equal(assembleEmail('bob@acme.cn', aliyun, aliEnt.domainIdx), 'bob@acme.cn');

  // Partial typing of '@aliyun.com' or incomplete custom domain must NEVER prematurely jump to enterprise!
  for (const partial of ['bob@', 'bob@a', 'bob@al', 'bob@aliyun', 'bob@aliyun.co', 'bob@acme.']) {
    const res = splitEmailForProvider(partial, aliyun);
    assert.equal(res.matched, false, `partial "${partial}" must not trigger freeEmail enterprise jump`);
    assert.equal(res.domainIdx, 0);
  }

  // iCloud, Yahoo, Enterprise providers
  assert.equal(getProviderById('icloud').domains[0].imapHost, 'imap.mail.me.com');
  assert.equal(getProviderById('yahoo').domains[0].imapHost, 'imap.mail.yahoo.com');
  assert.equal(getProviderById('exmail_qq').imapHost, 'imap.exmail.qq.com');
  assert.equal(getProviderById('feishu').imapHost, 'imap.feishu.cn');

  // NetEase Enterprise Mail (qiye_163): free full-domain email, HZ default + North China node, IMAP ID enabled
  const qiye163 = getProviderById('qiye_163');
  assert.equal(qiye163.imapHost, 'imaphz.qiye.163.com');
  assert.equal(qiye163.sendImapId, true);
  assert.equal(qiye163.domains.length, 0);
  assert.deepEqual(
    qiye163.imapNodes?.map((n) => n.host),
    ['imaphz.qiye.163.com', 'imap.qiye.163.com']
  );
  assert.equal(assembleEmail('student@whpu.edu.cn', qiye163, 0), 'student@whpu.edu.cn');
});
