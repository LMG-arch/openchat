// 只读元信息页共用的加载 composable（D-A-402）。
//
// 把 [MetadataLoadController] 的快照绑定到 Vue ref，供总览 / 注册配置 /
// 服务器设置三页共用；重试与晚到响应判定都在纯 ESM 控制器里完成，本文件只做
// 「快照 → ref」的桥接，便于 node 判据直接测控制器而无需渲染组件。
import { onUnmounted, ref } from 'vue'
import { fetchServerMetadata } from '../api/client.js'
import { MetadataLoadController } from '../api/metadataLoad.js'

/**
 * @param {() => Promise<unknown>} [fetchMetadata] 缺省走已登记接口
 *   `GET /api/server/v1/metadata`；仅测试可注入。
 */
export function useMetadata(fetchMetadata = () => fetchServerMetadata()) {
  const controller = new MetadataLoadController(fetchMetadata)
  const state = ref(controller.snapshot)
  let disposed = false

  /** 发起一次加载（首次进入与「重试」按钮共用）；组件卸载后不再写 ref。 */
  async function load() {
    const pending = controller.load()
    // D-A-526：同步发布 loading 快照，避免重试期间页面仍停留在错误态且允许重复连点。
    if (!disposed) state.value = controller.snapshot
    const snapshot = await pending
    if (!disposed) state.value = snapshot
  }

  function dispose() {
    disposed = true
  }

  // D-A-446：三页经 `<component :is>` 切换时旧组件会卸载；若不在卸载时停写，
  // 晚到的快照仍会写入已卸载组件的 ref，`disposed` 守卫形同虚设。setup 内注册。
  onUnmounted(dispose)

  return { state, load, dispose }
}
