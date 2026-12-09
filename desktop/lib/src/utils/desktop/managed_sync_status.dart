class ManagedSyncStatus {
  const ManagedSyncStatus({
    required this.state,
    required this.startedAt,
    required this.error,
  });

  final String state;
  final String startedAt;
  final String? error;

  bool get running => state != 'SUCCESS' && state != 'ERROR';
}
