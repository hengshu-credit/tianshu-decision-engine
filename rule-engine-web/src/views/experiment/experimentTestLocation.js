export function experimentTestLocation(row, versionId) {
  return {
    path: '/test',
    query: {
      targetType: 'EXPERIMENT', targetId: row.id, mode: 'OFFLINE',
      ...(row.projectId ? { projectId: row.projectId } : {}),
      ...(versionId ? { versionId } : {}),
    },
  }
}
