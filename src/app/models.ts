import { CatalogField, FieldRule } from './source-report';
export type JobStatus = 'queued' | 'running' | 'completed' | 'failed';
export type ReportStepStatus = 'pending' | 'running' | 'completed' | 'failed' | 'stopped' | 'skipped';
export interface ReportStep {
  name: string; label: string; status: ReportStepStatus;
  startedAt?: string; completedAt?: string; readCount?: number; writeCount?: number; outputRows?: number;
  attempt?: number; error?: string;
}
export interface ReportDefinition { id: string; name: string; description: string; nightOnly: boolean; parameterType: 'period' | 'date' | 'dynamic'; requiresAccount?: boolean;
  source?: string; version?: number; revision?: number; fields?: CatalogField[]; rules?: FieldRule[]; }
export interface ReportParameters { startDate?: string; endDate?: string; asOfDate?: string; department: string; account?: string; }
export interface TimeWindow { start: string; end: string; }
export interface Catalog {
  reports: ReportDefinition[];
  departments: { id: string; name: string }[];
  config: { maxPeriodDays: number; retentionDays: number; timeZone: string; nightStartHour: number; nightEndHour: number; };
  serverTime: string;
  nextNightWindow: TimeWindow;
}
export interface ReportJob {
  id: number; reportId: string; reportName: string; parameters: ReportParameters;
  status: JobStatus; stage: string; createdAt: string; startedAt?: string; completedAt?: string; expiresAt?: string;
  result?: { fileName: string; sizeBytes: number; rowCount: number };
  error?: { code: string; message: string; at: string }; nextWindow?: TimeWindow;
  source?: string; revision?: number; trial?: boolean; fields?: CatalogField[]; definitionVersion?: number; batchInstanceId?: number; executionId?: number;
  steps?: ReportStep[]; canRestart?: boolean;
}
export interface JobList { items: ReportJob[]; total: number; allCount: number; updatedAt: string; }
export interface ReportNotification { id: number; jobId: number; title: string; createdAt: string; read: boolean; }
