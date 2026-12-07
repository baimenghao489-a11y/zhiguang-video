import {
  PROJECT_GROUP_QUERY_KEY,
  UNGROUPED_SELECTION,
  parseGroupSelection,
} from "./project-group-selection";

/** 复刻分组选中态：全部 / 未分组 / 具体分组 id */
export type ReplicaGroupSelection = "all" | "ungrouped" | string;

export { UNGROUPED_SELECTION, parseGroupSelection };

/** 复刻工作台与项目页共用同一个 `?group=` 查询参数（两者是不同路由，互不干扰）。 */
export const REPLICA_GROUP_QUERY_KEY = PROJECT_GROUP_QUERY_KEY;

export function studioHref(selection: ReplicaGroupSelection): string {
  if (selection === "all") return "/studio";
  return `/studio?${REPLICA_GROUP_QUERY_KEY}=${selection}`;
}
