// Relative paths: dev server proxies to API (see setupProxy.js); production can set REACT_APP_API_URL
const API_BASE = process.env.REACT_APP_API_URL || '';

const DEFAULT_CHART_DAYS = 150;

export const DEFAULT_MARKET_ID = 'us-massive';

export function marketById(id, profiles) {
  return profiles.find((m) => m.id === id || m.aliases?.includes(id)) ?? profiles[0] ?? null;
}

export async function fetchMarkets() {
  const res = await fetch(apiPath('/markets'));
  if (!res.ok) throw new Error(`Market profiles: ${res.status}`);
  return res.json();
}

export function marketRoot(market) {
  return `/markets/${market.country}/${market.provider}`;
}

function apiPath(path, searchParams = {}) {
  const params = new URLSearchParams(searchParams).toString();
  return `${API_BASE}${path}${params ? `?${params}` : ''}`;
}

export async function fetchMarketDataStatus(market) {
  const res = await fetch(apiPath(`${marketRoot(market)}/data-status`));
  if (!res.ok) throw new Error(`Market data status: ${res.status}`);
  return res.json();
}

export async function fetchScreens() {
  const res = await fetch(apiPath('/markets/screens'));
  if (!res.ok) throw new Error(`Screen options: ${res.status}`);
  return res.json();
}

export async function fetchIncomeStatements(market, ticker, signal) {
  const res = await fetch(apiPath(`${marketRoot(market)}/income-statements/${encodeURIComponent(ticker)}`), { signal });
  if (!res.ok) throw new Error(`Income statements: ${res.status}`);
  return res.json();
}

/**
 * Fetch a watchlist by name for a market.
 * @param {{ country: string, provider: string }} market
 * @param {string} name - Watchlist name (e.g. 'SEPA')
 * @param {string} [day] - Optional date (YYYY-MM-DD) for historical
 */
export async function fetchWatchlist(market, name, day) {
  const url = apiPath(`${marketRoot(market)}/watchlists/${encodeURIComponent(name)}`, day ? { day } : {});
  const res = await fetch(url);
  if (!res.ok) {
    const detail = await res.text().catch(() => '');
    throw new Error(detail || `Watchlist ${name}: ${res.status}`);
  }
  return res.json();
}

/**
 * Fetch OHLC quote history for a ticker in a market.
 * @param {{ country: string, provider: string }} market
 * @param {string} ticker
 */
export async function fetchQuotes(market, ticker) {
  return (await fetchQuoteHistory(market, ticker)).slice(-DEFAULT_CHART_DAYS);
}

export async function fetchQuoteHistory(market, ticker, signal) {
  const url = apiPath(`${marketRoot(market)}/quotes/${encodeURIComponent(ticker)}`);
  const res = await fetch(url, { signal });
  if (!res.ok) throw new Error(`Quotes ${ticker}: ${res.status}`);
  const data = await res.json();
  return data.quotes || [];
}

const DESCRIPTION_CHUNK = 200;

export async function fetchDescription(market, ticker, signal) {
  const res = await fetch(apiPath(`${marketRoot(market)}/description/${encodeURIComponent(ticker)}`), { signal });
  if (!res.ok) throw new Error(`Description ${ticker}: ${res.status}`);
  return res.json();
}

/**
 * Company name and sector for chart headers.
 * Sector is the SIC description when the provider has one, otherwise "".
 * Tickers with no stored description are omitted.
 * @param {{ country: string, provider: string }} market
 * @param {string[]} tickers
 * @returns {Promise<Record<string, { companyName: string, sector: string }>>}
 */
export async function fetchDescriptions(market, tickers) {
  const unique = [...new Set(tickers.filter(Boolean))];
  if (!unique.length) return {};
  const chunks = [];
  for (let i = 0; i < unique.length; i += DESCRIPTION_CHUNK) {
    chunks.push(unique.slice(i, i + DESCRIPTION_CHUNK));
  }
  const parts = await Promise.all(
    chunks.map(async (chunk) => {
      const url = apiPath(`${marketRoot(market)}/descriptions`, { tickers: chunk.join(',') });
      const res = await fetch(url);
      if (!res.ok) throw new Error(`Descriptions: ${res.status}`);
      return res.json();
    })
  );
  return Object.assign({}, ...parts);
}

export { DEFAULT_CHART_DAYS };

async function fetchSection(market, section, signal) {
  const res = await fetch(apiPath(`${marketRoot(market)}/${section}`), { signal });
  if (!res.ok) throw new Error(await res.text().catch(() => '') || `${section}: ${res.status}`);
  return res.json();
}

export const fetchReportAgents = (market, signal) => fetchSection(market, 'report-agents', signal);
export const fetchReports = (market, signal, offset = 0, agentName = null) => {
  const agent = agentName === null ? '' : `&agentName=${encodeURIComponent(agentName)}`;
  return fetchSection(market, `reports?limit=50&offset=${offset}${agent}`, signal);
};
export const fetchPortfolios = (market, signal) => fetchSection(market, 'portfolios', signal);
export async function fetchPortfolioBenchmark(market, signal) {
  const [primary] = await fetchSection(market, 'indexes', signal);
  return primary ? fetchSection(market, `indexes/history?name=${encodeURIComponent(primary.symbol)}`, signal) : null;
}

export const fetchPortfolio = (market, signal, portfolioId = 'default') =>
  fetchSection(market, portfolioId === 'default' ? 'portfolio' : `portfolio?portfolioId=${encodeURIComponent(portfolioId)}`, signal);

export async function createPortfolio(market, account) {
  const res = await fetch(apiPath(`${marketRoot(market)}/portfolios`), {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(account),
  });
  if (!res.ok) throw new Error(await res.text().catch(() => '') || `Create portfolio: ${res.status}`);
  return res.json();
}
