import request from './request'

/**
 * 景区场次（唯一数据源在后端 spot-schedule.yml）。
 *
 * 前端原来写死了一份场次表，后端工具里又写死了一份，两边对不上
 * （前端 08:00 开场，导游说 10:00）—— 观众一对照就露馅。
 */
export function getSpotShows(date) {
  return request.get('/api/spot/shows', { params: { date }, timeout: 6000 })
}