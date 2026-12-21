/**
 * pending.js — 全局待发布 / 发布状态（顶栏提示、侧栏角标共用）。
 */
import * as api from './api.js';

let state = null; // 最近一次 /api/publish/state 的响应
const listeners = new Set();

export function getPending() {
  return state;
}

export function subscribePending(fn) {
  listeners.add(fn);
  try { fn(state); } catch (err) { console.error(err); }
  return () => listeners.delete(fn);
}

function emit() {
  for (const fn of listeners) {
    try { fn(state); } catch (err) { console.error(err); }
  }
}

/** 当页面已经拿到了最新状态（如发布中心）时，直接同步给全局 */
export function setPublishState(nextState) {
  if (!nextState) return;
  state = nextState;
  emit();
}

/** 拉取 /api/publish/state；失败时静默保留旧值（401 由 api 层统一处理） */
export async function refreshPending() {
  try {
    const next = await api.getPublishState();
    state = next;
    emit();
    return next;
  } catch (err) {
    return null;
  }
}

/** 只更新 pending 字段（概览接口也返回 pending） */
export function setPendingFromDashboard(pending) {
  if (!pending) return;
  state = state ? { ...state, pending } : { pending };
  emit();
}
