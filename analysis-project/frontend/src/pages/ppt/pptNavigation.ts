import type { RouteLocationNormalized, RouteLocationRaw } from 'vue-router';

const legacyQueries = {
  '/ppt-anomaly/keyword-config/board-handlers': { stateKey: 'pptBoardHandlers', keys: ['materialType', 'board'] },
  '/ppt-anomaly/notifications': { stateKey: 'pptNotificationFilters', keys: ['batchId', 'versionId', 'notificationType'] },
  '/ppt-anomaly/detail-links': { stateKey: 'pptDetailLinkContext', keys: ['batchId'] },
} as const;

/** Keep old links usable by moving their page context into the current history entry. */
export function cleanPptQuery(to: RouteLocationNormalized): RouteLocationRaw | undefined {
  const config = legacyQueries[to.path as keyof typeof legacyQueries];
  if (!config || !config.keys.some(key => key in to.query)) return;

  const query = { ...to.query };
  const context = Object.fromEntries(config.keys.map(key => {
    const value = query[key];
    delete query[key];
    return [key, value];
  }));
  return { path: to.path, query, hash: to.hash, state: { [config.stateKey]: context }, force: true };
}
