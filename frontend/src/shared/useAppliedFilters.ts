import { useEffect, useRef } from 'react';

/**
 * 按实际数据源和已应用的地址条件回填筛选。页码、每页条数和详情入口不参与比较。
 * 表单未挂载时传入空来源，重新进入列表后再恢复当前条件。
 */
export function useAppliedFilters(
  source: string | undefined,
  params: URLSearchParams,
  keys: readonly string[],
  restore: () => void,
) {
  const previous = useRef<{
    /** 实际选中的来源，默认来源首次写入地址时仍是同一来源。 */
    source: string;
    /** 上次回填所依据的路由参数。 */
    params: URLSearchParams;
  }>(undefined);

  useEffect(() => {
    if (!source) {
      // 当前页签或来源没有可用表单，不向未挂载的控件写值。
      previous.current = undefined;
      return;
    }
    const last = previous.current;
    // 同一范围内只比较筛选值，保留还没点查询的输入。
    if (last?.source === source && keys.every((key) => last.params.get(key) === params.get(key))) {
      return;
    }
    previous.current = { source, params };
    restore();
  }, [source, params, keys, restore]);
}
