import { onScopeDispose, ref, shallowRef } from "vue";
import { isAxiosError } from "axios";
import { useShadowAccess } from "../../stores/shadowAccess";

export function useShadowResource<T>(request: (signal: AbortSignal) => Promise<{ data: { data: T } }>) {
  const access = useShadowAccess();
  const data = shallowRef<T>();
  const loading = ref(false);
  const failed = ref(false);
  let controller: AbortController | undefined;

  async function load() {
    controller?.abort();
    const { signal } = controller = new AbortController();
    loading.value = true;
    data.value = undefined;
    failed.value = false;
    try {
      const response = await request(signal);
      if (!signal.aborted) data.value = response.data.data;
    } catch (error) {
      if (signal.aborted) return;
      if (isAxiosError(error) && error.response?.status === 403) access.clear();
      failed.value = true;
    } finally {
      if (!signal.aborted) loading.value = false;
    }
  }

  onScopeDispose(() => controller?.abort());
  return { data, loading, failed, load };
}
