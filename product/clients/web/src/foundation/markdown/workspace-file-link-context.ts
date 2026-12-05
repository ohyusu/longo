import { createContext } from "react";
import type { WorkspaceFileLink } from "./workspace-file-link";

export const WorkspaceFileLinkContext = createContext<((target: WorkspaceFileLink) => void) | undefined>(undefined);
