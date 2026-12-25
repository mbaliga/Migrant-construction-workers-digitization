-- Three more answers to "why can't I have this?": a detail that nobody has written down yet, and a worker who has stopped it.
-- English is the source; Telugu and Hindi are drafts that a native speaker must review.
SELECT set_config('app.role', 'system', true);
INSERT INTO tts_phrase (phrase_id, lang, text, source, needs_review)
SELECT p.phrase_id, l.lang, CASE l.lang WHEN 'en' THEN p.en WHEN 'te' THEN p.te ELSE p.hi END,
       CASE l.lang WHEN 'en' THEN 'human' ELSE 'machine_placeholder' END, l.lang <> 'en'
  FROM (VALUES
('reason.details_missing', 'We do not know yet if this fits you or your family. Ask us.', 'ఇది మీకు లేదా మీ కుటుంబానికి వర్తిస్తుందో లేదో మాకు ఇంకా తెలియదు. మమ్మల్ని అడగండి.', 'यह आपके या आपके परिवार के लिए है या नहीं, हमें अभी पता नहीं। हमसे पूछिए।'),
('reason.card_date_missing', 'Show us your card. We need the date on it.', 'మీ కార్డు మాకు చూపించండి. దాని మీద ఉన్న తేదీ మాకు కావాలి.', 'अपना कार्ड हमें दिखाइए। उस पर लिखी तारीख हमें चाहिए।'),
('reason.paused', 'You have stopped this. Say yes again to see what you can get.', 'మీరు దీన్ని ఆపారు. మీకు ఏమి దొరుకుతుందో చూడటానికి మళ్ళీ అవును అనండి.', 'आपने इसे रोक दिया है। आपको क्या मिल सकता है, यह देखने के लिए फिर से हाँ कहिए।')
  ) AS p (phrase_id, en, te, hi) CROSS JOIN (VALUES ('en'), ('te'), ('hi')) AS l (lang)
ON CONFLICT DO NOTHING;
