import { computed, ref, watch } from "vue";
import { defineStore } from "pinia";
import { fetchShadowAccess, type ShadowAccess } from "../api/shadow";
import { useAuthStore } from "./auth";

export const useShadowAccess = defineStore("shadowAccess", () => {
  const auth = useAuthStore();
  const access = ref<ShadowAccess>();
  let version = 0;

  const admin = computed(() => auth.isAdmin && access.value?.admin === true);
  const projects = computed(() => access.value?.projects ?? []);
  const visible = computed(() => auth.isLoggedIn && access.value?.visible === true
    && (admin.value || projects.value.length > 0));
  // Changing owner, project scope or rollout round invalidates every cached row and open detail.
  const scope = computed(() => admin.value ? "admin" : projects.value
    .map(p => `${p.projectId}:${p.roundNo}`).sort().join(","));

  function clear() {
    version++;
    access.value = undefined;
  }

  watch([() => auth.token, () => auth.user?.userId, () => auth.role], clear, { flush: "sync" });

  async function refresh() {
    // The shared HTTP client authenticates with localStorage, which another tab can replace.
    if (!auth.isLoggedIn || auth.token !== window.localStorage.getItem("code-reviewer-token")) {
      clear();
      return false;
    }
    const current = ++version;
    try {
      const { data: { data } } = await fetchShadowAccess(auth.token);
      if (current !== version) return false;
      access.value = data?.visible === true && Array.isArray(data.projects)
        && (data.admin === false || (data.admin === true && auth.isAdmin)) ? data : undefined;
      return visible.value;
    } catch {
      if (current === version) clear();
      return false;
    }
  }

  return { visible, admin, projects, scope, clear, refresh };
});
