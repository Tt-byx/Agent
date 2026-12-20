import request from './request'

/**
 * 拍照识景。
 *
 * <p>图片在上传前已经由 ChatInput 压到最长边 1024、JPEG 0.8，
 * 这里只负责按接口约定的字段名提交，不再重复处理图片。
 *
 * @param {File|Blob} file 压缩后的图片文件
 * @param {object} [options]
 * @param {string} [options.visitorToken] 游客凭证（可选，未登录时用于关联讲解记录）
 * @returns {Promise<object>} 统一信封里的 data：识别成功或 recognized:false
 */
export function recognizeSpot(file, { visitorToken } = {}) {
  const form = new FormData()
  form.append('file', file)
  if (visitorToken) form.append('visitorToken', visitorToken)

  return request.post('/api/vision/recognize', form, {
    // 只声明 multipart/form-data，不手写 boundary：浏览器会按实际表单补齐
    headers: { 'Content-Type': 'multipart/form-data' },
  })
}
