/**
 * ECharts 按需注册入口：只打包实际用到的图表与组件。
 *
 * 直接 `import * as echarts from 'echarts'` 会把全部图表类型（地图、关系图、
 * 3D 等）一起打进包体。这里统一收口，新增图表时在此登记一次即可。
 */
import * as echarts from 'echarts/core'
import { BarChart, CandlestickChart, LineChart } from 'echarts/charts'
import {
  AxisPointerComponent,
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  MarkAreaComponent,
  MarkLineComponent,
  TooltipComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([
  BarChart,
  CandlestickChart,
  LineChart,
  AxisPointerComponent,
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  MarkAreaComponent,
  MarkLineComponent,
  TooltipComponent,
  CanvasRenderer,
])

export default echarts
export type { EChartsType } from 'echarts/core'
