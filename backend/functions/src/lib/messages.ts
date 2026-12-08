/**
 * Server-side push notification copy in every launch language. Notifications
 * are rendered in the recipient's locale (stored on their device record).
 * Rule of thumb: never mention claims to a wish owner.
 */

export type Locale = "en" | "he" | "ar" | "ru";
export const SUPPORTED_LOCALES: readonly Locale[] = ["en", "he", "ar", "ru"];

export function resolveLocale(raw: string | undefined | null): Locale {
  const base = (raw ?? "en").toLowerCase().split(/[-_]/)[0] ?? "en";
  if (base === "iw") return "he"; // legacy Java code for Hebrew
  return (SUPPORTED_LOCALES as readonly string[]).includes(base) ? (base as Locale) : "en";
}

export interface Message {
  title: string;
  body: string;
}

type Vars = Record<string, string | number>;

function fill(template: string, vars: Vars): string {
  return template.replace(/\{(\w+)\}/g, (_, key: string) => String(vars[key] ?? ""));
}

const TEMPLATES = {
  selfUpcoming: {
    en: { title: "Your {occasion} is {inDays}", body: "Your people will be looking soon. Add a few wishes?" },
    he: { title: "{occasion} שלך {inDays}", body: "האנשים שלך יציצו בקרוב. אולי תוסיפו כמה משאלות?" },
    ar: { title: "مناسبتك ({occasion}) {inDays}", body: "سيبحث أحبّاؤك قريبًا. هل تضيف بعض الأمنيات؟" },
    ru: { title: "{occasion} {inDays}", body: "Близкие скоро заглянут в ваш список. Добавите пару желаний?" },
  },
  othersUpcoming: {
    en: { title: "{name}'s {occasion} is {inDays}", body: "Take a look at the list. Some wishes are still open." },
    he: { title: "{occasion} של {name} {inDays}", body: "הציצו ברשימה. יש עוד משאלות פנויות." },
    ar: { title: "{occasion} {name} {inDays}", body: "ألقِ نظرة على القائمة. ما زالت هناك أمنيات متاحة." },
    ru: { title: "{occasion}: {name} — {inDays}", body: "Загляните в список — там ещё есть свободные желания." },
  },
  othersToday: {
    en: { title: "It's {name}'s {occasion} today", body: "Send some love." },
    he: { title: "היום {occasion} של {name}", body: "זה הזמן לשלוח קצת אהבה." },
    ar: { title: "اليوم {occasion} {name}", body: "أرسل بعض الحب." },
    ru: { title: "{name}: {occasion} — сегодня!", body: "Самое время поздравить." },
  },
  claimedWishChanged: {
    en: { title: "A wish you're getting was updated", body: "{name} changed \"{wish}\". Take a look before you buy." },
    he: { title: "משאלה שאתם קונים עודכנה", body: "{name} שינו את \"{wish}\". כדאי להציץ לפני הקנייה." },
    ar: { title: "تم تعديل أمنية ستشتريها", body: "عدّل {name} \"{wish}\". ألقِ نظرة قبل الشراء." },
    ru: { title: "Желание, которое вы дарите, изменилось", body: "{name} изменил(а) «{wish}». Проверьте перед покупкой." },
  },
  claimedWishRemoved: {
    en: { title: "A wish you're getting was removed", body: "{name} removed \"{wish}\" from their list." },
    he: { title: "משאלה שאתם קונים הוסרה", body: "{name} הסירו את \"{wish}\" מהרשימה." },
    ar: { title: "تمت إزالة أمنية ستشتريها", body: "أزال {name} \"{wish}\" من قائمته." },
    ru: { title: "Желание, которое вы дарите, удалено", body: "{name} удалил(а) «{wish}» из списка." },
  },
  claimedWishReceived: {
    en: { title: "A wish you're getting was received", body: "{name} got \"{wish}\"." },
    he: { title: "משאלה שאתם קונים התקבלה", body: "{name} קיבלו את \"{wish}\"." },
    ar: { title: "تم استلام أمنية ستشتريها", body: "حصل {name} على \"{wish}\"." },
    ru: { title: "Желание, которое вы дарите, получено", body: "{name} получил(а) «{wish}»." },
  },
  holidaySelf: {
    en: { title: "{holiday} is {inDays}", body: "Add a few wishes so your people know what would make you smile." },
    he: { title: "{holiday} {inDays}", body: "הוסיפו כמה משאלות, כדי שהאנשים שלכם ידעו מה ישמח אתכם." },
    ar: { title: "{holiday} {inDays}", body: "أضف بعض الأمنيات ليعرف أحبّاؤك ما يسعدك." },
    ru: { title: "{holiday} — {inDays}", body: "Добавьте пару желаний, чтобы близкие знали, что вас порадует." },
  },
  holidayOthers: {
    en: { title: "{holiday} is {inDays}", body: "See what your people are wishing for." },
    he: { title: "{holiday} {inDays}", body: "הציצו במה שהאנשים שלכם מאחלים לעצמם." },
    ar: { title: "{holiday} {inDays}", body: "اطّلع على ما يتمناه أحبّاؤك." },
    ru: { title: "{holiday} — {inDays}", body: "Посмотрите, о чём мечтают ваши близкие." },
  },
  holidayPartner: {
    en: { title: "{holiday} is {inDays}", body: "See what {name} is wishing for." },
    he: { title: "{holiday} {inDays}", body: "הציצו ברשימת המשאלות של {name}." },
    ar: { title: "{holiday} {inDays}", body: "اطّلع على قائمة أمنيات {name}." },
    ru: { title: "{holiday} — {inDays}", body: "Загляните в список желаний: {name}." },
  },
} satisfies Record<string, Record<Locale, Message>>;

export type MessageKey = keyof typeof TEMPLATES;

const OCCASION_NAMES: Record<string, Record<Locale, string>> = {
  birthday: { en: "birthday", he: "יום ההולדת", ar: "عيد ميلاد", ru: "День рождения" },
  anniversary: { en: "anniversary", he: "יום הנישואין", ar: "ذكرى زواج", ru: "Годовщина" },
  holiday: { en: "holiday", he: "החג", ar: "عيد", ru: "Праздник" },
  custom: { en: "special day", he: "היום המיוחד", ar: "يوم مميّز", ru: "Особый день" },
};

export function occasionName(kind: string, locale: Locale): string {
  return OCCASION_NAMES[kind]?.[locale] ?? OCCASION_NAMES.custom![locale];
}

/**
 * "in 7 days" in each language's own plural forms and digits ("tomorrow" for 1): Hebrew uses the
 * dual (בעוד יומיים), Arabic the dual and its plural forms (بعد يومين، بعد ٧ أيام، بعد ١٤ يومًا),
 * Russian its three forms (через 2 дня, через 5 дней, через 21 день).
 */
export function inDays(days: number, locale: Locale): string {
  const n = new Intl.NumberFormat(locale).format(days);
  const form = new Intl.PluralRules(locale).select(days);
  switch (locale) {
    case "he":
      return days === 1 ? "מחר" : days === 2 ? "בעוד יומיים" : `בעוד ${n} ימים`;
    case "ar":
      if (days === 1) return "غدًا";
      if (days === 2) return "بعد يومين";
      return form === "few" ? `بعد ${n} أيام` : form === "many" ? `بعد ${n} يومًا` : `بعد ${n} يوم`;
    case "ru":
      if (days === 1) return "завтра";
      return `через ${n} ${form === "one" ? "день" : form === "few" ? "дня" : "дней"}`;
    default:
      return days === 1 ? "tomorrow" : `in ${n} days`;
  }
}

export function render(key: MessageKey, locale: Locale, vars: Vars = {}): Message {
  const template = TEMPLATES[key][locale];
  const all: Vars = typeof vars.days === "number" ? { ...vars, inDays: inDays(vars.days, locale) } : vars;
  return { title: fill(template.title, all), body: fill(template.body, all) };
}
