export const isSupportedBranch = (name: string) => name.length > 0 && !/[,，;；\s?*\[]/u.test(name);

export const parseBranches = (value: string | null | undefined) =>
  Array.from(new Set((value || "").split(/[,，;；\s]+/).filter(Boolean)));

export const serializeBranches = (names: string[]) => {
  if (!names.every(isSupportedBranch)) {
    throw new Error("分支名不能包含逗号、分号、空白或通配符。");
  }
  return Array.from(new Set(names)).join(",");
};
