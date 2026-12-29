import React from "react";
import { ChevronLeft, ChevronRight } from "lucide-react";

export interface PaginationProps {
  page: number;
  totalPages: number;
  totalElements: number;
  onPageChange: (nextPage: number) => void;
  disabled?: boolean;
}

export const Pagination: React.FC<PaginationProps> = ({
  page,
  totalPages,
  totalElements,
  onPageChange,
  disabled = false,
}) => {
  const displayTotalPages = Math.max(1, totalPages);
  const canGoPrev = !disabled && page > 0;
  const canGoNext = !disabled && page + 1 < totalPages;

  return (
    <nav className="pagination-bar" aria-label="Emergency results pagination">
      <span className="field-hint">
        Page {page + 1} of {displayTotalPages} · {totalElements} total records
      </span>
      <div className="pagination-actions">
        <button
          type="button"
          className="btn"
          onClick={() => onPageChange(page - 1)}
          disabled={!canGoPrev}
        >
          <ChevronLeft size={16} aria-hidden="true" />
          Previous
        </button>
        <button
          type="button"
          className="btn"
          onClick={() => onPageChange(page + 1)}
          disabled={!canGoNext}
        >
          Next
          <ChevronRight size={16} aria-hidden="true" />
        </button>
      </div>
    </nav>
  );
};
