import { ApiSchedule } from './api-types';
import { ApiHttp, seg } from './http';

/** What can be asked of a schedule that exists. `stop-now` cancels the running step as well. */
export type ScheduleAction = 'pause' | 'resume' | 'run' | 'stop' | 'stop-now';

/** `/api/schedules` — agents run on time, one after the other. They are written through the API;
 *  the dashboard shows and steers them. */
export class SchedulesApi {
  constructor(private readonly http: ApiHttp) {}

  list(hostId: string, containerId: string): Promise<ApiSchedule[]> {
    return this.http.get(`/api/schedules?hostId=${seg(hostId)}&containerId=${seg(containerId)}`);
  }

  act(id: string, action: ScheduleAction): Promise<ApiSchedule> {
    return this.http.post(
      `/api/schedules/${seg(id)}/${action === 'stop-now' ? 'stop?now=true' : action}`);
  }

  remove(id: string): Promise<void> {
    return this.http.delete(`/api/schedules/${seg(id)}`);
  }
}
