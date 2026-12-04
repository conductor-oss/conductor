import ExpandMoreIcon from "@mui/icons-material/ExpandMore";
import {
  Accordion,
  AccordionDetails,
  AccordionProps,
  AccordionSummary,
  Box,
  SxProps,
  Theme,
  Typography,
  alpha,
} from "@mui/material";
import { ReactNode, useState } from "react";

const ACCORDION_HEIGHT = 51;

export const PanelAccordion = ({
  children,
  sx = {},
  title,
  headerAction,
  defaultExpanded = false,
  ...rest
}: {
  children: ReactNode;
  sx?: SxProps<Theme>;
  title: ReactNode;
  headerAction?: ReactNode;
  defaultExpanded?: boolean;
} & AccordionProps) => {
  const [isExpanded, setIsExpanded] = useState(defaultExpanded);

  const summary = (
    <AccordionSummary
      expandIcon={<ExpandMoreIcon sx={{ color: alpha("#4C4E64", 0.54) }} />}
      sx={{
        px: 5,
        minHeight: ACCORDION_HEIGHT,
        "&.Mui-expanded": {
          minHeight: ACCORDION_HEIGHT,
          width: "100%",
          bgcolor: "#F3FBFF",
        },
        "&:hover": {
          bgcolor: "#F3FBFF",
        },
        "& .MuiAccordionSummary-content": {
          display: "flex",
          alignItems: "center",
          justifyContent: "space-between",
          width: "100%",
        },
        "& .MuiAccordionSummary-content.Mui-expanded": {
          margin: 0,
        },
      }}
    >
      <Typography
        sx={{
          color: "#1A1A1A",
          fontWeight: 600,
          fontSize: 16,
          lineHeight: "24px",
        }}
      >
        {title}
      </Typography>
    </AccordionSummary>
  );

  return (
    <Accordion
      expanded={isExpanded}
      onChange={() => setIsExpanded(!isExpanded)}
      sx={{
        "&.Mui-expanded": {
          margin: 0,
        },
        ...sx,
      }}
      {...rest}
    >
      {headerAction ? (
        <Box
          sx={{
            display: "grid",
            gridTemplateColumns: "minmax(0, 1fr) auto auto",
            alignItems: "center",
            "& .MuiAccordionSummary-root": {
              gridArea: "1 / 1 / 2 / -1",
              display: "grid",
              gridTemplateColumns: "subgrid",
            },
            "& .MuiAccordionSummary-expandIconWrapper": { gridColumn: 3 },
          }}
        >
          {summary}
          <Box sx={{ gridArea: "1 / 2", zIndex: 1, mr: 2 }}>{headerAction}</Box>
        </Box>
      ) : (
        summary
      )}
      <AccordionDetails
        sx={{
          p: 0,
        }}
      >
        {children}
      </AccordionDetails>
    </Accordion>
  );
};
