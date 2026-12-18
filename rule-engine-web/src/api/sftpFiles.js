import request from './request'

const endpoint = source => '/rule/sftp/files/' + encodeURIComponent(source)

export function listFiles({ source, projectId }, path, signal) {
  return request.get(endpoint(source) + '/list', { params: { projectId, path }, signal, inlineError: true })
}

export function getFile({ source, projectId }, path, preview, signal) {
  return request.get(endpoint(source) + '/content', {
    params: { projectId, path, preview }, responseType: 'blob', signal, timeout: 120000,
  })
}

export function changeFile({ source, projectId }, action, path, destination) {
  return request.post(endpoint(source) + '/' + action, null, { params: { projectId, path, destination } })
}

export function uploadFile({ source, projectId }, path, file, signal, onUploadProgress) {
  const body = new FormData()
  body.append('file', file)
  return request.post(endpoint(source) + '/upload', body, {
    params: { projectId, path }, signal, onUploadProgress, timeout: 300000,
  })
}
