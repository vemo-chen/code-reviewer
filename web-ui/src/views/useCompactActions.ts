import { onUnmounted, ref } from "vue";

export function useCompactActions() {
  const screen = window.matchMedia("(max-width: 720px)");
  const compact = ref(screen.matches);
  const update = () => { compact.value = screen.matches; };
  screen.addEventListener("change", update);
  onUnmounted(() => screen.removeEventListener("change", update));
  return compact;
}
