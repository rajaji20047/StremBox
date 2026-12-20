'use strict';
const shapes = {
  download: '<path d="M12 3v12m-5-5 5 5 5-5M4 16v3a1.5 1.5 0 0 0 1.5 1.5h13A1.5 1.5 0 0 0 20 19v-3"/>',
  miniPlayer: '<rect x="2.2" y="4.1" width="19.6" height="15.8" rx="2.5"/><rect x="11.3" y="11" width="7.2" height="5.7" rx=".8" stroke="none" fill="currentColor"/><path d="m6 8 2.6 2.6"/>',
  love: '<g stroke="none" fill="currentColor"><path d="M9.8 6.8c1.65-1.5 2.7-3.15 3.02-5.03.23-1.4 2.7-1 2.96 1.02.15 1.17-.06 2.12-.4 3.04h5.42c1.58 0 2.55 1.19 2.19 2.6l-1.41 5.38c-.24.93-1.01 1.63-2.09 1.63h-1.23l.45-1.77c.58-2.2-.71-4.38-3.15-4.38h-3.47a5.55 5.55 0 0 0-.45-2.42A3.46 3.46 0 0 0 10.2 5.5Z"/><rect x="1" y="13.5" width="3.34" height="8.2" rx=".88"/><path d="M5.55 13.59c1.96-1.95 3.42-3.86 3.66-5.88.19-1.29 2.04-.67 2.41.61.33 1 .08 2.43-.39 3.63h4.48c1.42 0 2.05.96 1.79 2.19l-1.58 6.08c-.27 1.02-1.1 1.53-2.26 1.53H8l-2.45-1.04Z"/></g>', 
  wall: '<path d="M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z"/>',
  rows: '<path d="M3 5h3v3H3zM3 16h3v3H3zM10 6.5h11M10 17.5h11"/>',
  handset: '<rect x="5.5" y="2" width="13" height="20" rx="2.5"/><path d="M10.5 18.5h3"/>',
  phones: '<path d="M3 16v-4a9 9 0 0 1 18 0v4"/><rect x="3" y="12" width="5" height="9" rx="2"/><rect x="16" y="12" width="5" height="9" rx="2"/>',
  captions: '<path d="M2 4h20v14h-4v3l-5-3H2zM6 9h4m3 0h5M6 13h7m3 0h2"/>',
  home: '<path d="M3 9.7 11 3a1.6 1.6 0 0 1 2 0l8 6.7v9.9c0 .9-.7 1.4-1.5 1.4h-5v-6.8h-5V21h-5C3.7 21 3 20.5 3 19.6z"/>',
  hot: '<path d="M7 2h10M4.5 5.5h15"/><rect x="2" y="9" width="20" height="12.6" rx="2.6"/><path d="m10 12.4 5 2.9-5 2.9z" fill="currentColor" stroke-width=".8"/>',
  search: '<circle cx="10.45" cy="10.45" r="7.9"/><path d="m16.4 16.4 5 5"/>',
  list: '<path d="M5 4.5C5 3 6 2 7.5 2h9C18 2 19 3 19 4.5V22l-7-4.6L5 22z"/>',
  play: '<path d="M5.2 3.8a1.5 1.5 0 0 1 2.3-1.3l14 8.25a1.47 1.47 0 0 1 0 2.5l-14 8.25a1.5 1.5 0 0 1-2.3-1.3z" fill="currentColor" stroke="none"/>',
  close: '<path d="m5 5 14 14M19 5 5 19"/>',
  plus: '<path d="M12 3.5v17M3.5 12h17"/>',
  tick: '<path d="m3 12 6 6L21 6"/>',
  down: '<path d="m5 9 7 7 7-7"/>',
  right: '<path d="m9 5 7 7-7 7"/>',
  back: '<path d="M21 12H3m8-8-8 8 8 8"/>',
  bell: '<path d="M5 10a7 7 0 0 1 14 0c0 3.8 1.1 5.1 2 6.3.6.9.1 1.7-.9 1.7H3.9c-1 0-1.5-.8-.9-1.7C3.9 15.1 5 13.8 5 10ZM9.6 21q2.4 2.1 4.8 0M12 1.7v1"/>',
  external: '<path d="M14 4h6v6M20 4l-9 9M19 13.5V19a1.5 1.5 0 0 1-1.5 1.5h-12A1.5 1.5 0 0 1 4 19V7A1.5 1.5 0 0 1 5.5 5.5H11"/>',
  share:
    '<path d="m8.1 10.4 7.9-4.3m-7.9 7.5 7.9 4.3"/><circle cx="5.4" cy="12" r="3"/><circle cx="18.6" cy="4.8" r="3"/><circle cx="18.6" cy="19.2" r="3"/>',
  like: '<path d="M3 10h4v11H3zM7 10c2.7-2.6 4.2-4.5 4.7-7 .3-1.7 2.8-1.1 3.1.6.3 1.7-.4 4-.8 5.4h5.4c1.7 0 2.6 1.6 2.2 3.2l-1.9 6.9c-.4 1.2-1.4 1.9-2.7 1.9h-7L7 19.6z"/>',
  heart: '<path d="M12 21S2 14.9 2 8.3C2 2.6 8.9.5 12 6c3.1-5.5 10-3.4 10 2.3C22 14.9 12 21 12 21Z"/>',
  seen: '<path d="M1.7 12S5 4.9 12 4.9 22.3 12 22.3 12 19 19.1 12 19.1 1.7 12 1.7 12Z"/><circle cx="12" cy="12" r="3.3"/>',
  options:
    '<g fill="currentColor" stroke="none"><circle cx="5" cy="12" r="1.9"/><circle cx="12" cy="12" r="1.9"/><circle cx="19" cy="12" r="1.9"/></g>',
  info: '<circle cx="12" cy="12" r="9.5"/><path d="M12 11v5.6m0-9.5v.3"/>',
  sort: '<path d="M3 7h12M3 12h9M3 17h6M18 20V4l-3 3m3-3 3 3"/>',
  calendar:
    '<rect x="3" y="4.5" width="18" height="17" rx="2.8"/><path d="M7.5 2v5m9-5v5M3 10h18m-14 5 3 3 6-6"/>',
  clock: '<circle cx="12" cy="12" r="9.6"/><path d="M12 6v6l4 2"/>',
  settings:
    '<path d="M10.2 2.4h3.6l.6 2.2a8 8 0 0 1 2.25.96l2.03-1.12 2.55 2.56-1.14 2.02c.4.73.74 1.48.9 2.28l2.22.64v3.6l-2.22.63c-.18.82-.49 1.56-.91 2.25l1.14 2.03-2.55 2.55-2.02-1.12c-.69.4-1.45.73-2.25.93l-.6 2.2h-3.6l-.61-2.2c-.78-.2-1.56-.53-2.25-.94l-2.03 1.13-2.55-2.55 1.13-2.04a8 8 0 0 1-.92-2.24l-2.2-.63v-3.6l2.2-.64a8 8 0 0 1 .92-2.28L2.75 7l2.55-2.56 2.02 1.12c.7-.42 1.47-.74 2.26-.96Z" transform="translate(1.2 -.36) scale(.90)" stroke-linejoin="round" stroke-width="1.96"/><circle cx="12" cy="12" r="3.45"/>',
  motion: '<path d="M3 7h5M1.5 12h4M3 17h5"/><circle cx="15" cy="12" r="7"/>',
  sliders:
    '<path d="M2.5 7h3m5 0h11m-19 10h11m5 0h3"/><circle cx="8" cy="7" r="2.5"/><circle cx="16" cy="17" r="2.5"/>',
  shuffle:
    '<path d="M3 6h1.3C11 6 12 18 18 18h3m-3-3 3 3-3 3M3 18h1.3c2.6 0 4.2-1.7 5.8-4m3.7-5C15.2 7.1 16.3 6 18 6h3m-3-3 3 3-3 3"/>',
  trash: '<path d="M3 5h18M9 5V2h6v3m4 0-1 15a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 5m5 5v7m4-7v7"/>',
  star: '<path d="m12 2 3.1 6.4 7.1 1-5.1 5 1.2 7.1-6.3-3.3-6.3 3.3 1.2-7.1-5.1-5 7.1-1z" fill="currentColor" stroke-width=".7"/>',
  folder:
    '<path d="M2 18V5a1.5 1.5 0 0 1 1.5-1.5h5l3 3h9A1.5 1.5 0 0 1 22 8v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2Z"/>',
  link: '<path d="m9 15 6-6m-5-3 2-2a5.65 5.65 0 0 1 8 8l-2 2M6 10l-2 2a5.65 5.65 0 0 0 8 8l2-2"/>',
  edit: '<path d="m3 16 13-13q1-1 2 0l3 3q1 1 0 2L8 21H3zM14 5l5 5"/>',
  refresh: '<path d="M20.5 12a8.5 8.5 0 1 1-2.5-6M20.5 3.5v5h-5"/>',
};
function icon(name, size = 24, on = false) {
  return `<svg class="ic i-${name}" width="${size}" height="${size}" viewBox="0 0 24 24" aria-hidden="true" fill="${on ? 'currentColor' : 'none'}" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">${shapes[name]}</svg>`;
}
