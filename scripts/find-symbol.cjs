'use strict';

const { posix: path } = require('node:path');

/**
 * @sps map.find-symbol
 * @what Rank literal file and declaration matches without regard to case, adding tests named after matching sources.
 * @params term - File name, relative path or symbol text to look up.
 * @params entries - Inventory declarations with file, name and one-based line.
 * @params files - Repository-relative paths with slash separators, including data and documentation.
 * @sideEffects none
 * @returns Up to ten location strings, one best match per file, or an empty array for blank or unmatched input.
 */
function findSymbol(term, entries, files) {
  const query = term.trim().toLowerCase().replaceAll('\\', '/').replace(/^\.\//, '');
  if (!query) return [];

  const hits = new Map();
  const tests = new Map();
  for (const file of files) {
    const relative = file.toLowerCase();
    const { base, name } = path.parse(relative);
    const test = base.match(/^(.+?)(?:test\.java|\.(?:test|spec)\.[cm]?[jt]sx?)$/);
    if (test) {
      if (!tests.has(test[1])) tests.set(test[1], []);
      tests.get(test[1]).push(file);
    }
    if (!relative.includes(query)) continue;
    let rank = 8;
    if (relative === query || base === query || name === query) rank = 0;
    else if (base.startsWith(query)) rank = 4;
    else if (base.includes(query)) rank = 6;
    hits.set(file, { rank, text: file });
  }

  for (const { file, name, line } of entries) {
    const symbol = name.toLowerCase();
    if (!symbol.includes(query)) continue;
    const rank = symbol === query || symbol.endsWith('.' + query) ? 2 : 7;
    if (!hits.has(file) || hits.get(file).rank > rank) {
      hits.set(file, { rank, text: `${file}:${line}  ${name}` });
    }
  }

  // A test may live in a different module. Keep its own match if that is stronger.
  for (const [file, { rank }] of [...hits]) {
    const stem = path.parse(file).name.toLowerCase();
    for (const test of tests.get(stem) ?? []) {
      if (!hits.has(test) || hits.get(test).rank > rank + 1) {
        hits.set(test, { rank: rank + 1, text: test });
      }
    }
  }
  return [...hits.values()].sort((a, b) => a.rank - b.rank || a.text.localeCompare(b.text))
    .slice(0, 10).map(hit => hit.text);
}

module.exports = { findSymbol };
