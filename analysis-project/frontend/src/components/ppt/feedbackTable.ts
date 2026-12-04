interface CellPosition {
  cell: HTMLTableCellElement;
  row: number;
  column: number;
  height: number;
}

/** 按表格中的实际位置索引单元格，保留从 Excel 粘贴的合并区域。 */
function mapTable(table: HTMLTableElement) {
  const rows = Array.from(table.rows);
  const grid: HTMLTableCellElement[][] = rows.map(() => []);
  const positions = new Map<HTMLTableCellElement, CellPosition>();
  const sectionEnds = new Map(rows.map((row, index) => [row.parentElement, index + 1]));
  for (const [rowIndex, row] of rows.entries()) {
    const rowsInSection = sectionEnds.get(row.parentElement)! - rowIndex;
    let column = 0;
    for (const cell of Array.from(row.cells)) {
      while (grid[rowIndex][column]) column++;
      const height = Math.min(cell.rowSpan || rowsInSection, rowsInSection);
      positions.set(cell, { cell, row: rowIndex, column, height });
      for (let y = rowIndex; y < rowIndex + height; y++) {
        for (let x = column; x < column + cell.colSpan; x++) grid[y][x] = cell;
      }
      column += cell.colSpan;
    }
  }
  return { rows, positions, grid };
}

/** 删除选中单元格起始位置对应的一行或一列，并返回可继续编辑的单元格。 */
export function deleteTablePart(table: HTMLTableElement, selected: HTMLTableCellElement, part: 'row' | 'column') {
  const { rows, positions } = mapTable(table);
  const target = positions.get(selected);
  if (!target) return selected;
  if (part === 'row') {
    for (const { cell, row, column, height } of positions.values()) {
      if (row > target.row || row + height <= target.row || height === 1) continue;
      cell.rowSpan = height - 1;
      if (row === target.row) {
        const nextRow = rows[row + 1];
        const following = Array.from(nextRow.cells).find(other => positions.get(other)!.column > column);
        nextRow.insertBefore(cell, following ?? null);
      }
    }
    rows[target.row].remove();
  } else {
    for (const { cell, column } of positions.values()) {
      if (column > target.column || column + cell.colSpan <= target.column) continue;
      if (cell.colSpan > 1) cell.colSpan--;
      else cell.remove();
    }
  }

  const { grid } = mapTable(table);
  const cells = grid[Math.min(target.row, grid.length - 1)];
  const nextCell = cells?.[target.column] ?? cells?.find(Boolean)
    ?? grid.find(row => row.some(Boolean))?.find(Boolean);
  if (!nextCell) table.remove();
  return nextCell;
}
