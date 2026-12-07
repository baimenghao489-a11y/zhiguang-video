/** 项目分组选中态：全部 / 未分组 / 具体分组 id */
export type ProjectGroupSelection = "all" | "ungrouped" | string;

/** 选中态走 URL query，保证刷新与深链都能回到同一个分组视图 */
export const PROJECT_GROUP_QUERY_KEY = "group";

export const UNGROUPED_SELECTION = "ungrouped";

export function parseGroupSelection(value: string | null | undefined): ProjectGroupSelection {
  if (!value) return "all";
  if (value === UNGROUPED_SELECTION) return UNGROUPED_SELECTION;
  return /^\d+$/.test(value) ? value : "all";
}

export function projectsHref(selection: ProjectGroupSelection): string {
  if (selection === "all") return "/projects";
  return `/projects?${PROJECT_GROUP_QUERY_KEY}=${selection}`;
}
