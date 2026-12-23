import { lazy, type ComponentType } from "react";

export type PlatformPanelModule<Props> = Partial<
  Record<string, ComponentType<Props>>
>;

export function loadPlatformPanel<Props extends object>(
  modules: Record<string, () => Promise<PlatformPanelModule<Props>>>,
  fileName: string,
  exportName: string,
): ComponentType<Props> {
  const MissingPanel = () => (
    <div
      role="status"
      className="rounded-lg border border-dashed border-slate-300 p-6 text-sm text-slate-600"
    >
      Feature panel <code>{fileName}</code> is not available in this build.
    </div>
  );

  const load = modules[`./${fileName}.tsx`];
  if (!load) {
    return MissingPanel;
  }

  return lazy(async () => {
    const module = await load();
    return { default: module.default ?? module[exportName] ?? MissingPanel };
  });
}
