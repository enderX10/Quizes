// Shows the game in the language chosen by the host. English texts are the keys of a language file;
// a text that is missing there stays in English.
function t(text, ...values) {
    const texts = (window.LANGUAGE && LANGUAGE.texts) || {};
    const own = Object.prototype.hasOwnProperty.call(texts, text) && texts[text] || text;
    return own.replace(/\{(\d)\}/g, (all, i) => i in values ? values[i] : all);
}

// Elements marked with data-t have their English text translated.
function applyTexts() {
    document.querySelectorAll('[data-t]').forEach(e => {
        if (e.englishText === undefined) e.englishText = e.textContent.trim();
        e.textContent = t(e.englishText);
    });
    document.querySelectorAll('[data-t-placeholder]').forEach(e => { e.placeholder = t(e.dataset.tPlaceholder); });
}

// The host may choose another language while players already have the page open.
function loadLanguage(id) {
    if (id === undefined || (window.LANGUAGE && LANGUAGE.id === id)) return;
    const s = document.createElement('script');
    s.src = '/language.js?id=' + encodeURIComponent(id);
    s.onload = () => { applyTexts(); s.remove(); };
    document.head.appendChild(s);
}
document.addEventListener('DOMContentLoaded', applyTexts);
