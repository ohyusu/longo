/** Renderer modals own keyboard and native-menu command focus while open. */
export function modalCommandSurfaceOpen(root: ParentNode = document): boolean {
  return root.querySelector('[role="dialog"], [role="alertdialog"]') !== null;
}
