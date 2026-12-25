// People in Slovakia get the Slovak page: their phone's time zone or language says so, nothing is looked up or sent.
// Whatever someone picks with the SK / EN switch wins and is remembered on their device.
{
  let picked = null;
  try { picked = localStorage.getItem('lang'); } catch {}
  const slovak = /^sk\b/i.test(navigator.language) || Intl.DateTimeFormat().resolvedOptions().timeZone === 'Europe/Bratislava';
  if (document.documentElement.lang === 'en' && (picked ? picked === 'sk' : slovak)) location.replace('sk/' + location.search + location.hash);

  addEventListener('click', e => {
    const link = e.target.closest?.('.lang a');
    if (link) try { localStorage.setItem('lang', link.lang); } catch {}
  });
}
