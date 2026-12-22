// Every word on the site lives here. Facts about the board come from its own website and Form XXVII
// (docs/forms); facts about the apps come from docs/PLAY_RELEASE.md, docs/crypto.md and docs/DECISIONS.md.
import { wall } from './wall.mjs';

const BOARD = 'https://tbocwwb.telangana.gov.in';
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);
const tel = (p) => `<a href="tel:${esc(p.replace(/[^\d+]/g, ''))}">${esc(p)}</a>`;
const mail = (m) => `<a href="mailto:${esc(m)}">${esc(m)}</a>`;
const list = (items) => `<ul class="list">${items.map((i) => `<li><span>${i}</span></li>`).join('')}</ul>`;
const rows = (items) => `<dl class="rows">${items.map(([a, b]) => `<div><dt>${a}</dt><dd>${b}</dd></div>`).join('')}</dl>`;

const anyOpen = (c) => Object.values(c.doors).some((d) => d.open);

function contact(c) {
  const o = c.ngo, r = [];
  if (o.phone) r.push(['Call', tel(o.phone) + (o.hours ? `<br>${esc(o.hours)}` : '')]);
  if (o.whatsapp) r.push(['WhatsApp', `<a href="https://wa.me/${o.whatsapp.replace(/\D/g, '')}">${esc(o.whatsapp)}</a>`]);
  if (o.email) r.push(['Email', mail(o.email)]);
  if (o.address) r.push(['Office', esc(o.address)]);
  return r.length ? rows(r) : '<p class="lede">Our phone number and email are not ready yet. They will be on this page as soon as they are.</p>';
}

function grievance(c) {
  const g = c.grievance;
  if (!g.name) return '<p class="soft">The name and contact of our complaint officer will be here before the apps open.</p>';
  return `<p>${esc(g.name)}${g.phone ? `<br>${tel(g.phone)}` : ''}${g.email ? `<br>${mail(g.email)}` : ''}</p>`;
}

function doors(c) {
  const D = [
    ['worker', 'worker', 'Worker', 'Your mobile number and a code sent by SMS. You can also use the Ankita app.', 'See your registration, your renewal date and your benefits.'],
    ['field-tech', 'tech', 'Field tech', 'An invite from the office, then your fingerprint, in the Ankita Field app.', 'Register workers on site and follow up on their claims.'],
    ['admin', 'admin', 'Admin', 'Your work account.', 'See registrations, renewals and claims for your area.'],
  ];
  return `<div class="doors">${D.map(([id, key, name, how, what]) => {
    const d = c.doors[key];
    return `<div class="door" id="${id}"><h3>${name}</h3><p>${what}</p><p>${how}</p>${d.open && d.url ? `<a class="btn main" href="${esc(d.url)}">Sign in</a>` : '<div class="now">Not open yet</div>'}</div>`;
  }).join('')}</div>`;
}

const SCHEMES = [
  ['Marriage gift', 'Unmarried women who are registered workers, and up to two daughters of a registered worker.'],
  ['Maternity benefit', 'Registered women workers, wives of registered workers, and up to two daughters of a registered worker. For two deliveries.'],
  ['Fatal accident relief', 'The nominee or family of a registered worker who dies in an accident, at work or anywhere else.'],
  ['Natural death relief', 'The nominee or family of a registered worker who dies of natural causes.'],
  ['Funeral expenses', 'The family of a registered worker who has died.'],
  ['Disability relief', 'A registered worker left with a permanent disability, full or partial, after an accident.'],
  ['Disability aids', 'Aids and appliances for a registered worker with a disability.'],
  ['Hospital relief', 'A registered worker in hospital after an accident or with a terminal illness.'],
  ['Skill training', 'Safety, hygiene and skills training for a registered worker’s family.'],
  ['Pension', 'A pension scheme for registered workers. Ask the board who can join now.'],
  ['Relief for unregistered workers', 'A worker who is not registered can still get some help after an accident at the worksite.'],
];

export const pages = [
  {
    path: '/', nav: null, title: 'Ankita: help with construction worker registration in Telangana',
    description: 'Help for construction and migrant workers in Telangana to register with the construction workers welfare board, renew on time and claim their benefits.',
    body: (c) => `
<section class="hero"><div class="wrap">
  <div>
    <h1>Registered, renewed, and never left out.</h1>
    <p class="lede">Ankita helps construction and migrant workers in Telangana register with the construction workers’ welfare board, renew on time, and claim the benefits that come with the card.</p>
    <div class="cta"><a class="btn main" href="/register">How to register</a><a class="btn" href="/help">Get help</a></div>
  </div>
  ${wall()}
</div></section>
${anyOpen(c) ? '' : '<div class="state"><div class="wrap"><p>We are getting ready. The apps and sign-in are not open yet.</p></div></div>'}
<section><div class="wrap">
  <h2>If you build, lift, dig, paint or wire, this is for you.</h2>
  <p class="lede">Masons, carpenters, centring workers, painters, electricians, plumbers and labourers can all register. So can workers who came to Telangana from another state.</p>
  <div class="cols">
    <div><h3>You get registered</h3><p>A field worker fills in the board’s form with you, at your site or where you live.</p></div>
    <div><h3>You know where it stands</h3><p>The Ankita app will show each step, from the form to the card, in English, Telugu or Hindi.</p></div>
    <div><h3>You don’t lose it</h3><p>If you don’t renew, your benefits can stop. We will remind you before the date on your card.</p></div>
  </div>
</div></section>
<section><div class="wrap">
  <h2>What the card can bring</h2>
  <ul class="names"><li>Accident relief</li><li>Hospital relief</li><li>Maternity benefit</li><li>Marriage gift</li><li>Disability relief</li><li>Funeral expenses</li><li>Skill training</li><li>Pension</li></ul>
  <a class="more" href="/schemes">Who each one is for</a>
</div></section>
<section><div class="wrap">
  <h2>Sign in</h2>
  ${doors(c)}
</div></section>`,
  },
  {
    path: '/register', nav: 'Register', title: 'How to register',
    description: 'Who can register as a construction worker in Telangana, what to keep ready, what the board charges and what happens after the form.',
    body: () => `
<section class="hero"><div class="wrap">
  <div>
    <h1>How to register</h1>
    <p class="lede">One form, a few papers and the board’s fee. A field worker fills in the form with you.</p>
  </div>
  ${wall()}
</div></section>
<section><div class="wrap">
  <h2>Who can register</h2>
  ${list(['You are 18 or older, and under 60.', 'You did construction work for at least 90 days in the last 12 months.', 'You work in Telangana. You can be from any state.'])}
</div></section>
<section><div class="wrap">
  <h2>Keep these ready</h2>
  <div class="cols two">
    ${list(['Two passport-size photographs', 'Aadhaar card', 'Ration card', 'Voter ID card', 'One more identity card or a bank passbook'])}
    ${list(['Your bank account number', 'Names and ages of your family', 'The name of your nominee, the person who gets the money if you die. If you are married, the form asks for your wife or husband.'])}
  </div>
  <p class="soft prose" style="margin-top:24px">If a paper is missing, tell the field worker. Don’t give away your original cards. The board needs copies.</p>
</div></section>
<section><div class="wrap">
  <h2>What the board charges</h2>
  ${rows([['<span class="fee">₹62</span>', '₹50 to register and ₹12 for one year.'], ['<span class="fee">₹110</span>', '₹50 to register and ₹60 for five years.']])}
  <p class="soft prose" style="margin-top:20px">This is the board’s own fee, printed on its Form XXVII. Ask for the receipt and keep it.</p>
</div></section>
<section><div class="wrap">
  <h2>What happens, step by step</h2>
  ${rows([
    ['We fill in the form', 'A field worker fills in the board’s Form XXVII with you, and the app keeps a copy.'],
    ['You agree', 'The field worker reads the notice to you in your language. You say yes with your signature or thumb impression, or you say no.'],
    ['The board checks it', 'The form, papers and fee receipt go to the labour officer for your area. Only the board can approve it.'],
    ['You get your card', 'Check the spelling of your name and your nominee’s name the same day.'],
    ['You renew', 'Renew before the date on your card. Renewal costs ₹12 a year or ₹60 for five years.'],
  ])}
  <p class="soft prose" style="margin-top:20px">You can also apply without us, at the board or your local labour office. See <a href="${BOARD}">the board’s website</a>.</p>
</div></section>`,
  },
  {
    path: '/schemes', nav: 'Schemes', title: 'Schemes for registered workers',
    description: 'The Telangana construction workers welfare board’s schemes in plain words, and who each one is for.',
    body: () => `
<section class="hero"><div class="wrap"><div>
  <h1>What a registered worker can claim</h1>
  <p class="lede">These are the schemes the board lists on its website. The board decides every claim and pays the money.</p>
</div></div></section>
<section style="padding-top:0"><div class="wrap">
  ${rows(SCHEMES)}
</div></section>
<section><div class="wrap">
  <h2>Before you count on a benefit</h2>
  ${list(['Your registration must be in date. Renew it before it ends.', 'Some benefits start only after you have been registered for some time. Ask before you apply.', 'Amounts and rules change. We leave them out here so that you don’t plan around an old number.'])}
  <a class="more" href="${BOARD}">Today’s amounts, on the board’s website</a>
</div></section>`,
  },
  {
    path: '/help', nav: 'Help', title: 'Help and contact',
    description: 'How to reach Ankita, how to reach the welfare board, how to complain, and how to stay safe from fraud.',
    body: (c) => `
<section class="hero"><div class="wrap"><div>
  <h1>Help</h1>
  ${contact(c)}
</div></div></section>
<section><div class="wrap">
  <h2>Someone is hurt right now</h2>
  <p class="lede">Call <a href="tel:112">112</a>. It is India’s emergency number, and it is free.</p>
  <p class="soft prose" style="margin-top:10px">Afterwards, keep every hospital and police paper. They may be needed for a claim.</p>
</div></section>
<section><div class="wrap">
  <h2>Reach the board</h2>
  <p class="lede">For your card, your claim or a payment, the board has the final answer.</p>
  ${rows([
    ['Toll-free', tel('1800 3070 8787')],
    ['Office', `${tel('040 2344 7738')}<br>${tel('040 2344 7739')}`],
    ['Address', 'Telangana Building and Other Construction Workers Welfare Board, 1-1-18/73, T. Anjaiah Karmika Samkshema Bhavan, RTC X Roads, Chikkadpally, Hyderabad 500020'],
    ['Website', `<a href="${BOARD}">tbocwwb.telangana.gov.in</a>`],
  ])}
</div></section>
<section><div class="wrap">
  <h2>Stay safe</h2>
  ${list(['Never tell anyone your PIN or the code sent to your phone. We will not ask for it.', 'The board’s fee is on the form. Ask for a receipt for any money you pay.', 'Nobody can promise that the board will approve a form or a claim.'])}
</div></section>
<section id="complaints"><div class="wrap">
  <h2>Make a complaint</h2>
  ${grievance(c)}
</div></section>`,
  },
  {
    path: '/sign-in', nav: null, title: 'Sign in',
    description: 'Sign in to Ankita as a worker, a field tech or an admin.',
    body: (c) => `
<section class="hero"><div class="wrap"><div>
  <h1>Sign in</h1>
  ${anyOpen(c) ? '<p class="lede">Choose who you are.</p>' : '<p class="lede">Sign-in is not open yet. If anyone asks you for a sign-in code in Ankita’s name today, don’t give it.</p>'}
</div></div></section>
<section style="padding-top:0"><div class="wrap">${doors(c)}</div></section>`,
  },
  {
    path: '/join', nav: null, noindex: true, title: 'Join as a field tech',
    description: 'For people invited to join the Ankita field team.',
    body: (c) => `
<section class="hero"><div class="wrap"><div>
  <h1>You’re invited to the field team</h1>
  <p class="lede">You join in the Ankita Field app, not on this page.</p>
</div></div></section>
<section style="padding-top:0"><div class="wrap">
  ${rows([
    ['Get the app', c.doors.tech.open ? 'Install Ankita Field from the link your office sent you.' : 'Ankita Field is not open yet. Your office will send you the link to install it.'],
    ['Open your invite again', 'With the app on your phone, tap the link in the first SMS. You can also type your employee code in the app.'],
    ['Enter your invite code', 'It came in a second SMS. Type it only in the app, and don’t send it to anyone.'],
    ['Use the phone you will work with', 'The app ties your account to that phone and your fingerprint. Your fingerprint stays on the phone.'],
  ])}
  <p class="soft prose" style="margin-top:20px">Didn’t expect an invite? You can ignore the message.</p>
</div></section>`,
  },
  {
    path: '/privacy', nav: null, title: 'Privacy notice',
    description: 'What the Ankita apps and website collect, why, who sees it, how long it is kept, and how to stop or delete it.',
    body: (c) => `
<section class="hero"><div class="wrap"><div>
  <h1>Privacy notice</h1>
  <p class="lede">What we collect, why, and how to stop it. It covers this website, the Ankita app for workers and the Ankita Field app for our field team.</p>
  ${c.privacy.approved ? `<p class="soft">Last changed on ${esc(c.privacy.updated)}.</p>` : '<p class="draft"><strong style="font-weight:500">This is a draft.</strong> The NGO that runs Ankita has not approved it yet. The apps are not open, so nobody’s details are being collected through them.</p>'}
</div></div></section>
<section class="legal"><div class="wrap"><div class="prose">
  <h2 style="margin-top:0">Who is responsible</h2>
  <p>${c.ngo.legalName ? `${esc(c.ngo.legalName)}${c.ngo.address ? `, ${esc(c.ngo.address)}` : ''}` : 'Ankita is run by an NGO. Its registered name and address will be here before the apps open.'}</p>

  <h2>This website</h2>
  <p>This website has no forms, no cookies, no ads and no visitor tracking. If you switch between light and dark, your phone remembers your choice and does not send it to us. Cloudflare delivers these pages, and it handles your internet address to do that and to block attacks.</p>

  <h2>If you are a worker</h2>
  <p>We collect what the board’s registration form asks for, and what a claim needs:</p>
  ${list([
    'Your name, age or date of birth, phone number, addresses, and your father’s or husband’s name',
    'Your Aadhaar number, ration card and other identity papers. Screens show only the last four digits of your Aadhaar.',
    'Your community, because the board’s form asks for it. Very few staff can see it.',
    'Your work, your employer, and where you came from if you moved for work',
    'Your family and nominee: names, ages and how they are related to you',
    'Your bank account, so that the board can pay you',
    'Your insurance schemes, if you have any',
    'Photos of the filled form and papers, and your signature or thumb impression',
    'A voice note, if you agree to record one',
    'The place and time where the form was filled in',
  ])}
  <p style="margin-top:.8em">If you speak to the Ankita app, your phone turns your words into text. The recording is not sent to us. The app does not track your location.</p>

  <h2>If you are on the field team</h2>
  ${list([
    'Your name, phone number, employee code and work region',
    'Your location when you check in, check out or register a worker. The app does not follow you at other times.',
    'Your phone’s model and a security key made on your phone, which prove that a record came from you. Your fingerprint never leaves your phone.',
    'Your shifts, the forms you filled in and the corrections made to them',
  ])}

  <h2>Why we collect it</h2>
  ${list([
    'To register you with the welfare board and renew your registration',
    'To tell you which benefits you can claim, and to help you claim them',
    'To check that records are real and stop misuse',
    'To improve our service, using records with names removed, and only if you say yes to this',
  ])}
  <p style="margin-top:.8em">We ask you for each of these permissions separately, and the notice is read to you in your language.</p>

  <h2>Who sees it</h2>
  ${list([
    'The Telangana Building and Other Construction Workers Welfare Board, to register you and pay your claims',
    'Our field workers and office staff, only for the area they work in. Each time staff open a worker’s full record, the system writes down who did it.',
    'Companies that run our servers and send our messages. They work on our instructions only.',
    'A licensed Aadhaar partner, if your Aadhaar has to be verified',
    'A court or government authority, when the law requires it',
  ])}
  <p style="margin-top:.8em">We do not sell your details. We do not share them for advertising.</p>

  <h2>How we protect it</h2>
  <p>Your details are encrypted on the field worker’s phone, on their way to us and where we store them. Your Aadhaar number has a separate lock of its own.</p>

  <h2>How long we keep it</h2>
  ${list([
    'Your registration record: until you ask us to delete it',
    'Sign-in codes: about one day after they expire',
    'A list of who opened or changed a record: we keep this after deletion too, to show that we did it properly',
  ])}

  <h2>How to stop</h2>
  <p>In the Ankita app, open My card, then My permissions. You can stop benefit reminders and the use of your data for research. If you stop benefit tracking, we can no longer tell you what you can claim until you allow it again.</p>
  <p>The permission to register you can’t be switched off in the app, because your record depends on it. You can ask us to delete the record instead.</p>

  <h2 id="delete">How to delete your details</h2>
  <p>Ask us through the <a href="/help">Help page</a>. We check that it is you, then delete your files and destroy the keys that unlock your record, so that nobody can read it again, not even us. The welfare board keeps its own copy, and only the board can change that.</p>

  <h2>Your rights</h2>
  <p>Under India’s Digital Personal Data Protection Act, 2023, you can ask to see your details, correct them, delete them, or name someone to act for you if you die or can’t act yourself. If we don’t settle your complaint, you can go to the Data Protection Board of India.</p>

  <h2>Children</h2>
  <p>The apps are for people aged 18 and over. We hold details of a child only when a parent or guardian gives them, as part of the family or as a nominee.</p>

  <h2>Complaints</h2>
  ${grievance(c)}

  <h2>Changes</h2>
  <p>If we change this notice, we will change it here first. If the change affects what you agreed to, we will ask you again.</p>
</div></div></section>`,
  },
  {
    path: '/404', nav: null, noindex: true, title: 'Page not found',
    description: 'This page does not exist.',
    body: () => `
<section class="hero"><div class="wrap"><div>
  <h1>This brick is missing.</h1>
  <p class="lede">The page you wanted isn’t here.</p>
  <div class="cta" style="margin-top:28px"><a class="btn main" href="/">Go to the start</a><a class="btn" href="/help">Get help</a></div>
</div></div></section>`,
  },
];
