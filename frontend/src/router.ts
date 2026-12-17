import { createRouter, createWebHistory } from "vue-router";
import CleanupManager from "./views/CleanupManager.vue";
import DataGeneration from "./views/DataGeneration.vue";
import ExecutionList from "./views/ExecutionList.vue";
import ProjectDetail from "./views/ProjectDetail.vue";
import ProjectList from "./views/ProjectList.vue";
import ReportList from "./views/ReportList.vue";
import ReportDetail from "./views/ReportDetail.vue";
import ResultArchive from "./views/ResultArchive.vue";
import ResultDetail from "./views/ResultDetail.vue";
import TaskEditor from "./views/TaskEditor.vue";
import TaskList from "./views/TaskList.vue";

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: "/",
      name: "projects",
      component: ProjectList,
    },
    {
      path: "/projects/:projectId",
      name: "project-detail",
      component: ProjectDetail,
    },
    {
      path: "/projects/:projectId/tasks/new",
      name: "task-editor",
      component: TaskEditor,
    },
    {
      path: "/tasks",
      name: "task-list",
      component: TaskList,
    },
    {
      path: "/tasks/new",
      name: "task-editor-standalone",
      component: TaskEditor,
    },
    {
      path: "/tasks/:taskId/edit",
      name: "task-editor-edit",
      component: TaskEditor,
    },
    {
      path: "/cleanup",
      name: "cleanup-manager",
      component: CleanupManager,
    },
    {
      path: "/tools",
      redirect: (to) => {
        const { tab, ...query } = to.query;
        if (tab === "parameters") return { name: "parameter-files", query };
        if (tab === "scenes") return { name: "generation-cases" };
        return { name: "data-generation", query: to.query };
      },
    },
    {
      path: "/tools/cases",
      name: "generation-cases",
      component: DataGeneration,
    },
    {
      path: "/tools/cases/:templateId",
      name: "generation-case-detail",
      component: DataGeneration,
    },
    {
      path: "/tools/parameters",
      name: "parameter-files",
      component: DataGeneration,
    },
    {
      path: "/tools/generation",
      name: "data-generation",
      component: DataGeneration,
    },
    {
      path: "/tools/generation/:templateId",
      name: "data-generation-detail",
      component: DataGeneration,
    },
    {
      path: "/projects/:projectId/executions",
      name: "execution-list",
      component: ExecutionList,
    },
    {
      path: "/executions",
      name: "execution-list-standalone",
      component: ExecutionList,
    },
    {
      path: "/results",
      name: "result-archive",
      component: ResultArchive,
    },
    {
      path: "/results/:resultId",
      name: "result-detail",
      component: ResultDetail,
    },
    {
      path: "/reports",
      name: "report-list",
      component: ReportList,
    },
    {
      path: "/reports/:reportId",
      name: "report-detail",
      component: ReportDetail,
    },
  ],
});
